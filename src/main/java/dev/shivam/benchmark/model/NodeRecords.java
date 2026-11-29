package dev.shivam.benchmark.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class NodeRecords {

    private NodeRecords() {
    }

    public record AttributeSpec(String key, String value) {
    }

    public record NodeBlueprint(
            String tempId,
            String parentTempId,
            String nodeKey,
            String nodeType,
            int tierLevel,
            String status,
            List<AttributeSpec> attributes
    ) {
    }

    public record NodeTreeView(
            long id,
            Long parentId,
            String tenantId,
            String nodeKey,
            String nodeType,
            int tierLevel,
            String status,
            Instant createdAt,
            Map<String, String> attributes,
            List<NodeTreeView> children
    ) {
    }

    public record OperationMetrics(
            String strategy,
            int nodesProcessed,
            int attributesProcessed,
            long elapsedMillis,
            double throughputNodesPerSec,
            long sqlStatementsExecuted
    ) {
    }

    public record VirtualThreadBenchmarkResult(
            int concurrentRequests,
            int semaphorePermits,
            long totalElapsedMillis,
            long avgLatencyMillis,
            long p95LatencyMillis,
            int totalNodesWritten
    ) {
    }

    public record BenchmarkComparisonReport(
            int nodesPerTree,
            int attributesPerNode,
            int totalRowsPerWriteRun,
            OperationMetrics naiveJpaWrite,
            OperationMetrics optimizedJdbcWrite,
            double writeSpeedupFactor,
            double writeSqlReductionRatio,
            OperationMetrics naiveJpaTreeRead,
            OperationMetrics optimizedCteTreeRead,
            double readSpeedupFactor,
            double readSqlReductionRatio,
            VirtualThreadBenchmarkResult virtualThreadConcurrency
    ) {
    }
}
