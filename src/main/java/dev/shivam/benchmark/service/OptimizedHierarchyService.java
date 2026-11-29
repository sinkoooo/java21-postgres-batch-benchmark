package dev.shivam.benchmark.service;

import dev.shivam.benchmark.model.NodeRecords.NodeBlueprint;
import dev.shivam.benchmark.model.NodeRecords.NodeTreeView;
import dev.shivam.benchmark.model.NodeRecords.OperationMetrics;
import dev.shivam.benchmark.repository.OptimizedJdbcNodeRepository;
import dev.shivam.benchmark.repository.OptimizedJdbcNodeRepository.ReadTreeResult;
import dev.shivam.benchmark.repository.OptimizedJdbcNodeRepository.WriteStats;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.Semaphore;

/**
 * Coordinates Optimized JDBC Batching + PostgreSQL Recursive CTE queries.
 * Enforces a Semaphore bulkhead sized below HikariCP max-pool-size so high-fanout
 * Java 21 Virtual Threads wait cleanly on heap instead of exhausting DB connections.
 */
@Service
public class OptimizedHierarchyService {

    private final OptimizedJdbcNodeRepository jdbcRepository;
    private final Semaphore dbPermitBulkhead;
    private final int maxPermits;

    public OptimizedHierarchyService(
            OptimizedJdbcNodeRepository jdbcRepository,
            @Value("${benchmark.concurrency-permits:12}") int maxPermits
    ) {
        this.jdbcRepository = jdbcRepository;
        this.maxPermits = Math.max(2, maxPermits);
        this.dbPermitBulkhead = new Semaphore(this.maxPermits);
    }

    public OperationMetrics saveHierarchyBatch(String tenantId, List<NodeBlueprint> blueprints) {
        long startNanos = System.nanoTime();
        WriteStats stats = withDbBulkhead(() -> jdbcRepository.batchInsertHierarchy(tenantId, blueprints));
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        double throughput = elapsedMillis > 0
                ? (stats.nodesInserted() * 1000.0) / elapsedMillis
                : stats.nodesInserted() * 1000.0;

        return new OperationMetrics(
                "Optimized JdbcTemplate Batch + Hi/Lo Seq",
                stats.nodesInserted(),
                stats.attrsInserted(),
                elapsedMillis,
                round2(throughput),
                stats.sqlStatements()
        );
    }

    public TrackedOptimizedFetch fetchHierarchyCte(String tenantId) {
        long startNanos = System.nanoTime();
        ReadTreeResult result = withDbBulkhead(() -> jdbcRepository.fetchFullHierarchyCte(tenantId));
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        int nodeCount = NaiveHierarchyService.countNodes(result.roots());
        int attrCount = NaiveHierarchyService.countAttrs(result.roots());
        double throughput = elapsedMillis > 0
                ? (nodeCount * 1000.0) / elapsedMillis
                : nodeCount * 1000.0;

        OperationMetrics metrics = new OperationMetrics(
                "Optimized PostgreSQL WITH RECURSIVE CTE",
                nodeCount,
                attrCount,
                elapsedMillis,
                round2(throughput),
                result.sqlStatements()
        );
        return new TrackedOptimizedFetch(result.roots(), metrics);
    }

    public void cleanupTenant(String tenantId) {
        jdbcRepository.deleteTenantData(tenantId);
    }

    public int getMaxPermits() {
        return maxPermits;
    }

    private <T> T withDbBulkhead(java.util.function.Supplier<T> task) {
        try {
            dbPermitBulkhead.acquire();
            try {
                return task.get();
            } finally {
                dbPermitBulkhead.release();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for DB bulkhead permit", ex);
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public record TrackedOptimizedFetch(List<NodeTreeView> roots, OperationMetrics metrics) {
    }
}
