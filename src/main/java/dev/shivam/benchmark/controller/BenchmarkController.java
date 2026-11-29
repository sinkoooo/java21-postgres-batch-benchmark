package dev.shivam.benchmark.controller;

import dev.shivam.benchmark.model.NodeRecords.*;
import dev.shivam.benchmark.service.BenchmarkRunnerService;
import dev.shivam.benchmark.service.NaiveHierarchyService;
import dev.shivam.benchmark.service.OptimizedHierarchyService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class BenchmarkController {

    private final BenchmarkRunnerService runnerService;
    private final NaiveHierarchyService naiveService;
    private final OptimizedHierarchyService optimizedService;

    public BenchmarkController(
            BenchmarkRunnerService runnerService,
            NaiveHierarchyService naiveService,
            OptimizedHierarchyService optimizedService
    ) {
        this.runnerService = runnerService;
        this.naiveService = naiveService;
        this.optimizedService = optimizedService;
    }

    @PostMapping("/benchmark/run")
    public BenchmarkComparisonReport runSideBySideBenchmark(
            @RequestParam(defaultValue = "1000") int nodes,
            @RequestParam(defaultValue = "3") int attrsPerNode,
            @RequestParam(defaultValue = "24") int concurrentRequests
    ) {
        return runnerService.runFullComparison(nodes, attrsPerNode, concurrentRequests);
    }

    @PostMapping("/nodes/{tenantId}/naive")
    public OperationMetrics ingestNaive(@PathVariable String tenantId, @RequestBody List<NodeBlueprint> payload) {
        return naiveService.saveHierarchyNaive(tenantId, payload);
    }

    @PostMapping("/nodes/{tenantId}/batch")
    public OperationMetrics ingestBatch(@PathVariable String tenantId, @RequestBody List<NodeBlueprint> payload) {
        return optimizedService.saveHierarchyBatch(tenantId, payload);
    }

    @GetMapping("/nodes/{tenantId}/tree/naive")
    public NaiveHierarchyService.TrackedTreeFetch fetchNaive(@PathVariable String tenantId) {
        return naiveService.fetchHierarchyNaive(tenantId);
    }

    @GetMapping("/nodes/{tenantId}/tree/cte")
    public OptimizedHierarchyService.TrackedOptimizedFetch fetchCte(@PathVariable String tenantId) {
        return optimizedService.fetchHierarchyCte(tenantId);
    }
}
