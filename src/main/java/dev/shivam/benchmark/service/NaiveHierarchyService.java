package dev.shivam.benchmark.service;

import dev.shivam.benchmark.config.HibernateStatsTracker;
import dev.shivam.benchmark.config.HibernateStatsTracker.TrackedResult;
import dev.shivam.benchmark.model.NodeRecords.*;
import dev.shivam.benchmark.model.ResourceNodeEntity;
import dev.shivam.benchmark.repository.NaiveJpaNodeRepository;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class NaiveHierarchyService {

    private final NaiveJpaNodeRepository nodeRepository;
    private final EntityManager entityManager;
    private final HibernateStatsTracker statsTracker;

    public NaiveHierarchyService(
            NaiveJpaNodeRepository nodeRepository,
            EntityManager entityManager,
            HibernateStatsTracker statsTracker
    ) {
        this.nodeRepository = nodeRepository;
        this.entityManager = entityManager;
        this.statsTracker = statsTracker;
    }

    @Transactional
    public OperationMetrics saveHierarchyNaive(String tenantId, List<NodeBlueprint> blueprints) {
        List<NodeBlueprint> sorted = blueprints.stream()
                .sorted(Comparator.comparingInt(NodeBlueprint::tierLevel))
                .toList();

        TrackedResult<Integer> tracked = statsTracker.trackSqlCount(() -> {
            Map<String, ResourceNodeEntity> savedByTempId = HashMap.newHashMap(sorted.size());
            int attrCount = 0;

            for (NodeBlueprint bp : sorted) {
                ResourceNodeEntity parent = bp.parentTempId() == null
                        ? null
                        : savedByTempId.get(bp.parentTempId());

                ResourceNodeEntity entity = new ResourceNodeEntity(
                        tenantId, parent, bp.nodeKey(), bp.nodeType(), bp.tierLevel(), bp.status()
                );
                for (AttributeSpec attr : bp.attributes()) {
                    entity.addAttribute(attr.key(), attr.value());
                    attrCount++;
                }

                // IDENTITY primary keys force an immediate SQL INSERT per node & cascaded attribute row
                ResourceNodeEntity persisted = nodeRepository.save(entity);
                savedByTempId.put(bp.tempId(), persisted);
            }
            entityManager.flush();
            entityManager.clear();
            return attrCount;
        });

        double throughput = tracked.elapsedMillis() > 0
                ? (sorted.size() * 1000.0) / tracked.elapsedMillis()
                : sorted.size() * 1000.0;

        return new OperationMetrics(
                "Naive JPA (IDENTITY + Cascade)",
                sorted.size(),
                tracked.value(),
                tracked.elapsedMillis(),
                round2(throughput),
                tracked.sqlStatements()
        );
    }

    @Transactional(readOnly = true)
    public TrackedTreeFetch fetchHierarchyNaive(String tenantId) {
        // Clear L1 cache so lazy hydration hits the real DB cleanly like a fresh HTTP request
        entityManager.clear();

        TrackedResult<List<NodeTreeView>> tracked = statsTracker.trackSqlCount(() -> {
            List<ResourceNodeEntity> roots = nodeRepository.findByTenantIdAndParentIsNullOrderByIdAsc(tenantId);
            return roots.stream().map(this::mapRecursivelyWithLazyNPlusOne).toList();
        });

        int nodeCount = countNodes(tracked.value());
        int attrCount = countAttrs(tracked.value());
        double throughput = tracked.elapsedMillis() > 0
                ? (nodeCount * 1000.0) / tracked.elapsedMillis()
                : nodeCount * 1000.0;

        OperationMetrics metrics = new OperationMetrics(
                "Naive JPA (Lazy N+1 Hydration)",
                nodeCount,
                attrCount,
                tracked.elapsedMillis(),
                round2(throughput),
                tracked.sqlStatements()
        );
        return new TrackedTreeFetch(tracked.value(), metrics);
    }

    private NodeTreeView mapRecursivelyWithLazyNPlusOne(ResourceNodeEntity entity) {
        Map<String, String> attrs = new LinkedHashMap<>();
        entity.getAttributes().stream()
                .sorted(Comparator.comparing(a -> a.getAttrKey()))
                .forEach(a -> attrs.put(a.getAttrKey(), a.getAttrValue()));

        List<NodeTreeView> childViews = entity.getChildren().stream()
                .sorted(Comparator.comparingLong(ResourceNodeEntity::getId))
                .map(this::mapRecursivelyWithLazyNPlusOne)
                .toList();

        return new NodeTreeView(
                entity.getId(),
                entity.getParentId(),
                entity.getTenantId(),
                entity.getNodeKey(),
                entity.getNodeType(),
                entity.getTierLevel(),
                entity.getStatus(),
                entity.getCreatedAt(),
                Map.copyOf(attrs),
                childViews
        );
    }

    public static int countNodes(List<NodeTreeView> roots) {
        int total = 0;
        for (NodeTreeView node : roots) {
            total += 1 + countNodes(node.children());
        }
        return total;
    }

    public static int countAttrs(List<NodeTreeView> roots) {
        int total = 0;
        for (NodeTreeView node : roots) {
            total += node.attributes().size() + countAttrs(node.children());
        }
        return total;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public record TrackedTreeFetch(List<NodeTreeView> roots, OperationMetrics metrics) {
    }
}
