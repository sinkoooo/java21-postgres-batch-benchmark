package dev.shivam.benchmark.service;

import dev.shivam.benchmark.model.NodeRecords.*;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@Service
public class BenchmarkRunnerService {

    private final NaiveHierarchyService naiveService;
    private final OptimizedHierarchyService optimizedService;

    public BenchmarkRunnerService(
            NaiveHierarchyService naiveService,
            OptimizedHierarchyService optimizedService
    ) {
        this.naiveService = naiveService;
        this.optimizedService = optimizedService;
    }

    public BenchmarkComparisonReport runFullComparison(int nodesPerTree, int attrsPerNode, int concurrentVtRequests) {
        int clampedNodes = Math.max(20, Math.min(nodesPerTree, 10_000));
        int clampedAttrs = Math.max(1, Math.min(attrsPerNode, 10));
        int clampedConcurrency = Math.max(4, Math.min(concurrentVtRequests, 128));

        // 1. JVM JIT Warmup (small tree) so first-run classloading does not skew measurements
        runWarmup();

        String runId = UUID.randomUUID().toString().substring(0, 8);
        String naiveTenant = "bench-naive-" + runId;
        String optTenant = "bench-opt-" + runId;

        List<NodeBlueprint> treeBlueprint = generateBalancedFourTierTree(clampedNodes, clampedAttrs);

        // 2. Write Benchmarks
        OperationMetrics naiveWrite = naiveService.saveHierarchyNaive(naiveTenant, treeBlueprint);
        OperationMetrics optWrite = optimizedService.saveHierarchyBatch(optTenant, treeBlueprint);

        // 3. Tree Read Benchmarks (on identical persisted data shape)
        OperationMetrics naiveRead = naiveService.fetchHierarchyNaive(naiveTenant).metrics();
        OperationMetrics optRead = optimizedService.fetchHierarchyCte(optTenant).metrics();

        // 4. Java 21 Virtual Threads Concurrent Multi-Tenant Ingestion under Bounded Bulkhead
        VirtualThreadBenchmarkResult vtResult = runVirtualThreadBurst(clampedConcurrency, Math.min(clampedNodes, 250), clampedAttrs, runId);

        // 5. Cleanup benchmark rows
        optimizedService.cleanupTenant(naiveTenant);
        optimizedService.cleanupTenant(optTenant);

        double writeSpeedup = computeRatio(naiveWrite.elapsedMillis(), optWrite.elapsedMillis());
        double writeSqlReduction = computeRatio(naiveWrite.sqlStatementsExecuted(), optWrite.sqlStatementsExecuted());
        double readSpeedup = computeRatio(naiveRead.elapsedMillis(), optRead.elapsedMillis());
        double readSqlReduction = computeRatio(naiveRead.sqlStatementsExecuted(), optRead.sqlStatementsExecuted());

        return new BenchmarkComparisonReport(
                clampedNodes,
                clampedAttrs,
                clampedNodes * (1 + clampedAttrs),
                naiveWrite,
                optWrite,
                writeSpeedup,
                writeSqlReduction,
                naiveRead,
                optRead,
                readSpeedup,
                readSqlReduction,
                vtResult
        );
    }

    public List<NodeBlueprint> generateBalancedFourTierTree(int targetNodes, int attrsPerNode) {
        List<NodeBlueprint> nodes = new ArrayList<>(targetNodes);
        String rootTempId = "node-0";
        nodes.add(new NodeBlueprint(rootTempId, null, "org-root", "ORG", 0, "ACTIVE", buildAttrs(0, attrsPerNode)));

        if (targetNodes == 1) {
            return nodes;
        }

        // Branch across Tier 1 -> Tier 2 -> Tier 3 systematically
        int tier1Count = Math.min(8, Math.max(2, targetNodes / 50));
        List<String> tier1Ids = new ArrayList<>();
        for (int i = 0; i < tier1Count && nodes.size() < targetNodes; i++) {
            String tid = "node-" + nodes.size();
            tier1Ids.add(tid);
            nodes.add(new NodeBlueprint(tid, rootTempId, "region-" + i, "REGION", 1, "ACTIVE", buildAttrs(nodes.size(), attrsPerNode)));
        }

        List<String> tier2Ids = new ArrayList<>();
        int tier2Target = Math.min(targetNodes - nodes.size(), tier1Ids.size() * 6);
        for (int i = 0; i < tier2Target && nodes.size() < targetNodes; i++) {
            String tid = "node-" + nodes.size();
            String parentId = tier1Ids.get(i % tier1Ids.size());
            tier2Ids.add(tid);
            nodes.add(new NodeBlueprint(tid, parentId, "cluster-" + i, "CLUSTER", 2, "ACTIVE", buildAttrs(nodes.size(), attrsPerNode)));
        }

        List<String> leafParents = tier2Ids.isEmpty() ? tier1Ids : tier2Ids;
        int idx = 0;
        while (nodes.size() < targetNodes) {
            String tid = "node-" + nodes.size();
            String parentId = leafParents.get(idx % leafParents.size());
            nodes.add(new NodeBlueprint(tid, parentId, "endpoint-" + idx, "ENDPOINT", 3, idx % 20 == 0 ? "DEGRADED" : "ACTIVE",
                    buildAttrs(nodes.size(), attrsPerNode)));
            idx++;
        }

        return nodes;
    }

    private void runWarmup() {
        String warmupNaive = "warmup-n-" + System.nanoTime();
        String warmupOpt = "warmup-o-" + System.nanoTime();
        List<NodeBlueprint> small = generateBalancedFourTierTree(25, 2);
        naiveService.saveHierarchyNaive(warmupNaive, small);
        naiveService.fetchHierarchyNaive(warmupNaive);
        optimizedService.saveHierarchyBatch(warmupOpt, small);
        optimizedService.fetchHierarchyCte(warmupOpt);
        optimizedService.cleanupTenant(warmupNaive);
        optimizedService.cleanupTenant(warmupOpt);
    }

    private VirtualThreadBenchmarkResult runVirtualThreadBurst(int requests, int nodesPerReq, int attrsPerNode, String runId) {
        List<NodeBlueprint> payload = generateBalancedFourTierTree(nodesPerReq, attrsPerNode);
        List<String> createdTenants = Collections.synchronizedList(new ArrayList<>(requests));
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>(requests));

        long burstStart = System.nanoTime();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<OperationMetrics>> futures = new ArrayList<>(requests);
            for (int i = 0; i < requests; i++) {
                final String tenantId = "vt-" + runId + "-" + i;
                createdTenants.add(tenantId);
                futures.add(executor.submit(() -> {
                    long t0 = System.nanoTime();
                    OperationMetrics metrics = optimizedService.saveHierarchyBatch(tenantId, payload);
                    latencies.add((System.nanoTime() - t0) / 1_000_000L);
                    return metrics;
                }));
            }
            for (Future<OperationMetrics> f : futures) {
                f.get();
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Virtual thread burst benchmark failed", ex);
        } finally {
            for (String tid : createdTenants) {
                optimizedService.cleanupTenant(tid);
            }
        }

        long totalMs = (System.nanoTime() - burstStart) / 1_000_000L;
        List<Long> sortedLatencies = latencies.stream().sorted().toList();
        long avgMs = sortedLatencies.isEmpty() ? 0L
                : Math.round(sortedLatencies.stream().mapToLong(Long::longValue).average().orElse(0));
        int p95Idx = sortedLatencies.isEmpty() ? 0 : Math.min(sortedLatencies.size() - 1, (int) Math.floor(sortedLatencies.size() * 0.95));
        long p95Ms = sortedLatencies.isEmpty() ? 0L : sortedLatencies.get(p95Idx);

        return new VirtualThreadBenchmarkResult(
                requests,
                optimizedService.getMaxPermits(),
                totalMs,
                avgMs,
                p95Ms,
                requests * nodesPerReq
        );
    }

    private static List<AttributeSpec> buildAttrs(int nodeIndex, int count) {
        List<AttributeSpec> list = new ArrayList<>(count);
        for (int k = 0; k < count; k++) {
            list.add(new AttributeSpec("cfg.param." + k, "val-" + nodeIndex + "-" + k));
        }
        return list;
    }

    private static double computeRatio(double baseline, double optimized) {
        double safeOpt = Math.max(1.0, optimized);
        return Math.round((baseline / safeOpt) * 100.0) / 100.0;
    }
}
