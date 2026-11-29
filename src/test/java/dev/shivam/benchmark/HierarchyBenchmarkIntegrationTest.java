package dev.shivam.benchmark;

import dev.shivam.benchmark.model.NodeRecords.*;
import dev.shivam.benchmark.service.BenchmarkRunnerService;
import dev.shivam.benchmark.service.NaiveHierarchyService;
import dev.shivam.benchmark.service.OptimizedHierarchyService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("local")
class HierarchyBenchmarkIntegrationTest {

    @Autowired
    private BenchmarkRunnerService benchmarkRunner;

    @Autowired
    private NaiveHierarchyService naiveService;

    @Autowired
    private OptimizedHierarchyService optimizedService;

    @Test
    void naiveAndOptimizedPathsProduceIdenticalTreeStructureAndAttributes() {
        List<NodeBlueprint> tree = benchmarkRunner.generateBalancedFourTierTree(60, 3);
        String naiveTenant = "parity-naive";
        String optTenant = "parity-opt";

        try {
            naiveService.saveHierarchyNaive(naiveTenant, tree);
            optimizedService.saveHierarchyBatch(optTenant, tree);

            var naiveFetch = naiveService.fetchHierarchyNaive(naiveTenant);
            var optFetch = optimizedService.fetchHierarchyCte(optTenant);

            assertThat(NaiveHierarchyService.countNodes(naiveFetch.roots())).isEqualTo(60);
            assertThat(NaiveHierarchyService.countNodes(optFetch.roots())).isEqualTo(60);
            assertThat(NaiveHierarchyService.countAttrs(naiveFetch.roots())).isEqualTo(180);
            assertThat(NaiveHierarchyService.countAttrs(optFetch.roots())).isEqualTo(180);

            // Optimized Recursive CTE always executes in 1 single SQL round-trip
            assertThat(optFetch.metrics().sqlStatementsExecuted()).isEqualTo(1L);
            // Naive lazy JPA executes many N+1 queries (1 root select + per-node child & attribute selects)
            assertThat(naiveFetch.metrics().sqlStatementsExecuted()).isGreaterThan(50L);

            assertTreesStructurallyEqual(naiveFetch.roots().getFirst(), optFetch.roots().getFirst());
        } finally {
            optimizedService.cleanupTenant(naiveTenant);
            optimizedService.cleanupTenant(optTenant);
        }
    }

    @Test
    void sideBySideBenchmarkDemonstratesSignificantSqlAndLatencyReduction() {
        BenchmarkComparisonReport report = benchmarkRunner.runFullComparison(1500, 3, 24);

        System.out.println("\n================ OBSERVED BENCHMARK REPORT (1500 nodes x 3 attrs = 6000 rows) ================");
        System.out.printf("Naive JPA Write      : %d ms | %d SQL statements | %.2f nodes/s%n",
                report.naiveJpaWrite().elapsedMillis(),
                report.naiveJpaWrite().sqlStatementsExecuted(),
                report.naiveJpaWrite().throughputNodesPerSec());
        System.out.printf("Optimized JDBC Write : %d ms | %d SQL statements | %.2f nodes/s (Speedup: %.2fx | SQL Reduction: %.2fx)%n",
                report.optimizedJdbcWrite().elapsedMillis(),
                report.optimizedJdbcWrite().sqlStatementsExecuted(),
                report.optimizedJdbcWrite().throughputNodesPerSec(),
                report.writeSpeedupFactor(),
                report.writeSqlReductionRatio());
        System.out.printf("Naive JPA Tree Read  : %d ms | %d SQL statements | %.2f nodes/s%n",
                report.naiveJpaTreeRead().elapsedMillis(),
                report.naiveJpaTreeRead().sqlStatementsExecuted(),
                report.naiveJpaTreeRead().throughputNodesPerSec());
        System.out.printf("Optimized CTE Read   : %d ms | %d SQL statements | %.2f nodes/s (Speedup: %.2fx | SQL Reduction: %.2fx)%n",
                report.optimizedCteTreeRead().elapsedMillis(),
                report.optimizedCteTreeRead().sqlStatementsExecuted(),
                report.optimizedCteTreeRead().throughputNodesPerSec(),
                report.readSpeedupFactor(),
                report.readSqlReductionRatio());
        System.out.printf("Virtual Threads Burst: %d concurrent trees (%d permits) -> %d total nodes in %d ms (avg: %d ms, p95: %d ms)%n",
                report.virtualThreadConcurrency().concurrentRequests(),
                report.virtualThreadConcurrency().semaphorePermits(),
                report.virtualThreadConcurrency().totalNodesWritten(),
                report.virtualThreadConcurrency().totalElapsedMillis(),
                report.virtualThreadConcurrency().avgLatencyMillis(),
                report.virtualThreadConcurrency().p95LatencyMillis());
        System.out.println("=============================================================================================\n");

        assertThat(report.optimizedJdbcWrite().sqlStatementsExecuted())
                .isLessThan(report.naiveJpaWrite().sqlStatementsExecuted() / 20);
        assertThat(report.optimizedCteTreeRead().sqlStatementsExecuted()).isEqualTo(1L);
        assertThat(report.naiveJpaTreeRead().sqlStatementsExecuted()).isGreaterThan(1000L);
        assertThat(report.virtualThreadConcurrency().totalNodesWritten()).isEqualTo(24 * 250);
    }

    private void assertTreesStructurallyEqual(NodeTreeView expected, NodeTreeView actual) {
        assertThat(actual.nodeKey()).isEqualTo(expected.nodeKey());
        assertThat(actual.nodeType()).isEqualTo(expected.nodeType());
        assertThat(actual.tierLevel()).isEqualTo(expected.tierLevel());
        assertThat(actual.status()).isEqualTo(expected.status());
        assertThat(actual.attributes()).containsExactlyInAnyOrderEntriesOf(expected.attributes());
        assertThat(actual.children()).hasSameSizeAs(expected.children());

        for (int i = 0; i < expected.children().size(); i++) {
            assertTreesStructurallyEqual(expected.children().get(i), actual.children().get(i));
        }
    }
}
