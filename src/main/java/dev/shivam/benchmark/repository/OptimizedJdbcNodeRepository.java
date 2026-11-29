package dev.shivam.benchmark.repository;

import dev.shivam.benchmark.model.NodeRecords.AttributeSpec;
import dev.shivam.benchmark.model.NodeRecords.NodeBlueprint;
import dev.shivam.benchmark.model.NodeRecords.NodeTreeView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Staff-hardened persistence path:
 * 1) Pre-allocates monotonically increasing BIGINT primary keys via hi/lo PostgreSQL sequences,
 *    preserving clustered PK B-tree locality while enabling full PreparedStatement batching.
 * 2) Chunks inserts in topological tier order with reWriteBatchedInserts=true.
 * 3) Hydrates entire arbitrary-depth trees + attributes in a SINGLE PostgreSQL WITH RECURSIVE CTE query.
 */
@Repository
public class OptimizedJdbcNodeRepository {

    private static final int NODE_SEQ_STRIDE = 500;
    private static final int ATTR_SEQ_STRIDE = 2000;

    private static final String INSERT_NODE_SQL = """
            INSERT INTO resource_node (id, tenant_id, parent_id, node_key, node_type, tier_level, status, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String INSERT_ATTR_SQL = """
            INSERT INTO node_attribute (id, node_id, attr_key, attr_value)
            VALUES (?, ?, ?, ?)
            """;

    private static final String RECURSIVE_TREE_CTE_SQL = """
            WITH RECURSIVE node_tree (id, tenant_id, parent_id, node_key, node_type, tier_level, status, created_at) AS (
                SELECT id, tenant_id, parent_id, node_key, node_type, tier_level, status, created_at
                FROM resource_node
                WHERE tenant_id = ? AND parent_id IS NULL
                UNION ALL
                SELECT c.id, c.tenant_id, c.parent_id, c.node_key, c.node_type, c.tier_level, c.status, c.created_at
                FROM resource_node c
                INNER JOIN node_tree nt ON c.parent_id = nt.id
            )
            SELECT nt.id, nt.tenant_id, nt.parent_id, nt.node_key, nt.node_type,
                   nt.tier_level, nt.status, nt.created_at,
                   a.attr_key, a.attr_value
            FROM node_tree nt
            LEFT JOIN node_attribute a ON a.node_id = nt.id
            ORDER BY nt.tier_level ASC, nt.id ASC, a.attr_key ASC
            """;

    private final JdbcTemplate jdbcTemplate;
    private final int batchChunkSize;

    public OptimizedJdbcNodeRepository(
            JdbcTemplate jdbcTemplate,
            @Value("${benchmark.batch-chunk-size:500}") int batchChunkSize
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.batchChunkSize = Math.max(50, batchChunkSize);
    }

    @Transactional
    public WriteStats batchInsertHierarchy(String tenantId, List<NodeBlueprint> blueprints) {
        if (blueprints.isEmpty()) {
            return new WriteStats(0, 0, 0L);
        }

        AtomicLong sqlStatements = new AtomicLong(0);

        // Sort strictly ascending by tierLevel so parents are guaranteed inserted prior to child FK checks
        List<NodeBlueprint> sortedNodes = blueprints.stream()
                .sorted(Comparator.comparingInt(NodeBlueprint::tierLevel))
                .toList();

        int totalAttrs = sortedNodes.stream().mapToInt(n -> n.attributes().size()).sum();

        long[] nodeIds = allocateSequenceSlice("node_batch_seq", sortedNodes.size(), NODE_SEQ_STRIDE, sqlStatements);
        long[] attrIds = allocateSequenceSlice("attr_batch_seq", totalAttrs, ATTR_SEQ_STRIDE, sqlStatements);

        Map<String, Long> tempIdToRealId = HashMap.newHashMap(sortedNodes.size());
        List<ResolvedNodeRow> resolvedNodes = new ArrayList<>(sortedNodes.size());
        List<ResolvedAttrRow> resolvedAttrs = new ArrayList<>(totalAttrs);

        int attrCursor = 0;
        Timestamp nowTs = Timestamp.from(Instant.now());

        for (int i = 0; i < sortedNodes.size(); i++) {
            NodeBlueprint bp = sortedNodes.get(i);
            long assignedId = nodeIds[i];
            tempIdToRealId.put(bp.tempId(), assignedId);

            Long parentId = bp.parentTempId() == null ? null : tempIdToRealId.get(bp.parentTempId());
            resolvedNodes.add(new ResolvedNodeRow(
                    assignedId, tenantId, parentId, bp.nodeKey(), bp.nodeType(),
                    bp.tierLevel(), bp.status(), nowTs
            ));

            for (AttributeSpec spec : bp.attributes()) {
                resolvedAttrs.add(new ResolvedAttrRow(attrIds[attrCursor++], assignedId, spec.key(), spec.value()));
            }
        }

        // Batch per tier level to guarantee FK safety across chunks in all isolation modes
        Map<Integer, List<ResolvedNodeRow>> byTier = new TreeMap<>();
        for (ResolvedNodeRow row : resolvedNodes) {
            byTier.computeIfAbsent(row.tierLevel(), ignored -> new ArrayList<>()).add(row);
        }

        for (List<ResolvedNodeRow> tierRows : byTier.values()) {
            executeChunkedNodeBatches(tierRows, sqlStatements);
        }
        executeChunkedAttrBatches(resolvedAttrs, sqlStatements);

        return new WriteStats(resolvedNodes.size(), resolvedAttrs.size(), sqlStatements.get());
    }

    @Transactional(readOnly = true)
    public ReadTreeResult fetchFullHierarchyCte(String tenantId) {
        List<NodeTreeView> trees = jdbcTemplate.query(
                RECURSIVE_TREE_CTE_SQL,
                this::extractTreesFromFlatRows,
                tenantId
        );
        return new ReadTreeResult(trees != null ? trees : List.of(), 1L);
    }

    @Transactional
    public void deleteTenantData(String tenantId) {
        jdbcTemplate.update(
                "DELETE FROM node_attribute WHERE node_id IN (SELECT id FROM resource_node WHERE tenant_id = ?)",
                tenantId
        );
        // Delete child tiers first to satisfy self-referencing FK constraint uniformly
        Integer maxTier = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(tier_level), -1) FROM resource_node WHERE tenant_id = ?",
                Integer.class,
                tenantId
        );
        if (maxTier != null) {
            for (int tier = maxTier; tier >= 0; tier--) {
                jdbcTemplate.update(
                        "DELETE FROM resource_node WHERE tenant_id = ? AND tier_level = ?",
                        tenantId, tier
                );
            }
        }
    }

    private long[] allocateSequenceSlice(String seqName, int count, int stride, AtomicLong sqlCounter) {
        long[] ids = new long[count];
        int index = 0;
        String sql = "SELECT nextval('" + seqName + "')";

        while (index < count) {
            Long baseObj = jdbcTemplate.queryForObject(sql, Long.class);
            sqlCounter.incrementAndGet();
            long base = baseObj != null ? baseObj : 1L;
            int take = Math.min(stride, count - index);
            for (int offset = 0; offset < take; offset++) {
                ids[index++] = base + offset;
            }
        }
        return ids;
    }

    private void executeChunkedNodeBatches(List<ResolvedNodeRow> rows, AtomicLong sqlCounter) {
        for (int start = 0; start < rows.size(); start += batchChunkSize) {
            List<ResolvedNodeRow> chunk = rows.subList(start, Math.min(start + batchChunkSize, rows.size()));
            jdbcTemplate.batchUpdate(INSERT_NODE_SQL, chunk, chunk.size(), (PreparedStatement ps, ResolvedNodeRow row) -> {
                ps.setLong(1, row.id());
                ps.setString(2, row.tenantId());
                if (row.parentId() != null) {
                    ps.setLong(3, row.parentId());
                } else {
                    ps.setNull(3, Types.BIGINT);
                }
                ps.setString(4, row.nodeKey());
                ps.setString(5, row.nodeType());
                ps.setInt(6, row.tierLevel());
                ps.setString(7, row.status());
                ps.setTimestamp(8, row.createdAt());
            });
            sqlCounter.incrementAndGet();
        }
    }

    private void executeChunkedAttrBatches(List<ResolvedAttrRow> rows, AtomicLong sqlCounter) {
        for (int start = 0; start < rows.size(); start += batchChunkSize) {
            List<ResolvedAttrRow> chunk = rows.subList(start, Math.min(start + batchChunkSize, rows.size()));
            jdbcTemplate.batchUpdate(INSERT_ATTR_SQL, chunk, chunk.size(), (PreparedStatement ps, ResolvedAttrRow row) -> {
                ps.setLong(1, row.id());
                ps.setLong(2, row.nodeId());
                ps.setString(3, row.attrKey());
                ps.setString(4, row.attrValue());
            });
            sqlCounter.incrementAndGet();
        }
    }

    private List<NodeTreeView> extractTreesFromFlatRows(ResultSet rs) throws SQLException {
        Map<Long, MutableNode> nodeLookup = new LinkedHashMap<>();
        List<MutableNode> roots = new ArrayList<>();

        while (rs.next()) {
            long id = rs.getLong("id");
            MutableNode node = nodeLookup.get(id);
            if (node == null) {
                long rawParentId = rs.getLong("parent_id");
                Long parentId = rs.wasNull() ? null : rawParentId;
                Timestamp ts = rs.getTimestamp("created_at");

                node = new MutableNode(
                        id,
                        parentId,
                        rs.getString("tenant_id"),
                        rs.getString("node_key"),
                        rs.getString("node_type"),
                        rs.getInt("tier_level"),
                        rs.getString("status"),
                        ts != null ? ts.toInstant() : Instant.EPOCH
                );
                nodeLookup.put(id, node);

                if (parentId == null) {
                    roots.add(node);
                } else {
                    MutableNode parent = nodeLookup.get(parentId);
                    if (parent != null) {
                        parent.children.add(node);
                    }
                }
            }

            String attrKey = rs.getString("attr_key");
            if (attrKey != null) {
                node.attributes.put(attrKey, rs.getString("attr_value"));
            }
        }

        return roots.stream().map(MutableNode::toImmutable).toList();
    }

    public record WriteStats(int nodesInserted, int attrsInserted, long sqlStatements) {
    }

    public record ReadTreeResult(List<NodeTreeView> roots, long sqlStatements) {
    }

    private record ResolvedNodeRow(
            long id, String tenantId, Long parentId, String nodeKey,
            String nodeType, int tierLevel, String status, Timestamp createdAt
    ) {
    }

    private record ResolvedAttrRow(long id, long nodeId, String attrKey, String attrValue) {
    }

    private static final class MutableNode {
        final long id;
        final Long parentId;
        final String tenantId;
        final String nodeKey;
        final String nodeType;
        final int tierLevel;
        final String status;
        final Instant createdAt;
        final Map<String, String> attributes = new LinkedHashMap<>();
        final List<MutableNode> children = new ArrayList<>();

        MutableNode(long id, Long parentId, String tenantId, String nodeKey,
                    String nodeType, int tierLevel, String status, Instant createdAt) {
            this.id = id;
            this.parentId = parentId;
            this.tenantId = tenantId;
            this.nodeKey = nodeKey;
            this.nodeType = nodeType;
            this.tierLevel = tierLevel;
            this.status = status;
            this.createdAt = createdAt;
        }

        NodeTreeView toImmutable() {
            List<NodeTreeView> immutableChildren = children.stream().map(MutableNode::toImmutable).toList();
            return new NodeTreeView(
                    id, parentId, tenantId, nodeKey, nodeType, tierLevel, status,
                    createdAt, Map.copyOf(attributes), immutableChildren
            );
        }
    }
}
