# Java 21 + PostgreSQL Batching & Recursive CTE Benchmark

> **Production proof repository** demonstrating how eliminating Hibernate N+1 writes/reads, replacing `GenerationType.IDENTITY` with Hi/Lo sequence chunking, hydrating hierarchical graphs with a single PostgreSQL `WITH RECURSIVE` CTE, and bounding **Java 21 Virtual Threads** behind a HikariCP `Semaphore` bulkhead slashes database round-trips by **285x–3001x**.

---

## Measured Results (Embedded PostgreSQL-Mode Baseline)

Executed locally via `./mvnw test` (`HierarchyBenchmarkIntegrationTest` on **1,500 four-tier hierarchy nodes × 3 attributes = 6,000 rows** per run, after JVM JIT warmup):

| Operation | Strategy | Elapsed Time | SQL Statements Executed | Throughput | Improvement |
| :--- | :--- | ---: | ---: | ---: | :--- |
| **Tree Write (6,000 rows)** | Naive JPA (`IDENTITY` + Cascade) | `2,986 ms` | `6,000` | `502.34 nodes/s` | Baseline |
| **Tree Write (6,000 rows)** | **`JdbcTemplate` Batch + Hi/Lo Seq** | **`207 ms`** | **`21`** | **`7,246.38 nodes/s`** | **`14.43x faster` / `285.71x fewer SQL`** |
| **Tree Read (1,500 nodes)** | Naive JPA (`LAZY` N+1 Traversal) | `1,194 ms` | `3,001` | `1,256.28 nodes/s` | Baseline |
| **Tree Read (1,500 nodes)** | **`WITH RECURSIVE` CTE + `LEFT JOIN`** | **`212 ms`** | **`1`** | **`7,075.47 nodes/s`** | **`5.63x faster` / `3,001x fewer SQL`** |

**Java 21 Virtual Threads Concurrent Burst Test (24 simultaneous multi-tenant tree writes, 250 nodes each = 6,000 nodes / 24,000 total rows):**
* **Bounded Permits:** `12` (`Semaphore` bulkhead protecting `maximum-pool-size=16` HikariCP pool)
* **Total Burst Wall Time:** `1,959 ms` | **Average Latency:** `363 ms` | **p95 Latency:** `502 ms`

*(Note: Over a network hop to an external PostgreSQL 16 instance, network RTT amplification widens the wall-clock gap even further because `6,000` round-trips × `0.5ms` network RTT adds ~3 full seconds of pure socket wait before disk I/O even starts.)*

---

## Core Architectural Decisions & Why Naive Spring Boot Apps Hit Walls

### 1. Why `GenerationType.IDENTITY` Silently Kills Hibernate Batching
Many Spring Boot teams set `hibernate.jdbc.batch_size=500` and wonder why batching still executes `INSERT` row-by-row. When entities use `GenerationType.IDENTITY`, Hibernate cannot know child/parent foreign keys without inserting immediately and reading back `RETURNING id`, disabling JDBC batching.
* **The Trade-Off Choice (`UUID` vs. `Hi/Lo BIGINT Sequence`):** Random `UUIDv4` allows client-side IDs, but scatters B-tree index inserts across buffer pool pages (write amplification). Instead, `OptimizedJdbcNodeRepository` pulls a contiguous slice using `nextval('node_batch_seq')` (`INCREMENT BY 500`), keeping **clustered `BIGINT` B-tree locality** while wiring all parent-child and attribute FKs **100% in memory** prior to issuing chunked `batchUpdate` packets (`reWriteBatchedInserts=true`).

### 2. Why `WITH RECURSIVE` CTE Beats ORM Entity Hydration
Walking a 4-tier resource hierarchy via JPA `.getChildren()` and `.getAttributes()` produces `1 + N + N = 2N + 1` SQL queries (verified via Hibernate `Statistics.getPrepareStatementCount()`).
* **Single Round-Trip Graph Assembly:** `RECURSIVE_TREE_CTE_SQL` traverses arbitrary tree depth inside PostgreSQL using composite covering indexes `(tenant_id, parent_id, id)` and `node_attribute(node_id, attr_key)`, returning flat tier-ordered rows reconstructed into immutable Java 21 `NodeTreeView` records in **O(N + A)** linear time.

### 3. Why Virtual Threads Without Bulkheading Starve PostgreSQL
Enabling `spring.threads.virtual.enabled=true` lets a JVM accept thousands of concurrent HTTP requests. Without downstream backpressure, thousands of virtual threads hammer `HikariDataSource.getConnection()`, timing out after `connection-timeout`.
* **Solution:** `OptimizedHierarchyService` guards DB work with a `Semaphore` sized below `maximum-pool-size` (`12 < 16`), parking burst virtual threads cheaply on JVM heap while keeping HikariCP connections flowing at peak DB utilization.

---

## Quick Start

### Option A: Zero-Dependency Local Verification (JDK 21+)
Runs the full Spring Boot context, schema creation, parity checks, and benchmark using H2 in `MODE=PostgreSQL`:
```bash
./mvnw test
```
Or launch the REST API locally using the `local` profile:
```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=local
curl -X POST "http://localhost:8080/api/v1/benchmark/run?nodes=1500&attrsPerNode=3&concurrentRequests=24"
```

### Option B: Full PostgreSQL 16 + `k6` Load Test (Docker)
```bash
docker compose up --build -d
k6 run k6/load-test.js
```

---

## Project Layout
```text
├── docker-compose.yml               # Tuned PostgreSQL 16 + ZGC App Stack
├── Dockerfile                       # Multi-stage JDK 21 / Generational ZGC image
├── k6/load-test.js                  # Concurrency & p95 SLA verification script
└── src/
    ├── main/resources/schema.sql    # Shared DDL, Hi/Lo sequences & composite indexes
    └── main/java/dev/shivam/benchmark/
        ├── config/HibernateStatsTracker.java
        ├── model/NodeRecords.java           # Immutable Java 21 Record contracts
        ├── repository/NaiveJpaNodeRepository.java
        ├── repository/OptimizedJdbcNodeRepository.java  # Hi/Lo Batch + WITH RECURSIVE CTE
        ├── service/NaiveHierarchyService.java
        ├── service/OptimizedHierarchyService.java       # Semaphore Bulkhead + Batch/CTE
        └── controller/BenchmarkController.java
```

---

## Architecture Audits & Consulting
* **15-Min B2B Discovery Call (EU / US East Overlap):** [Calendly](https://calendly.com/shivam681992/15-min-architecture-performance-audit-discovery)
* **Async Query Plan Reviews, Runbooks & 1:1 Mocks:** [topmate.io/shivam681992](https://topmate.io/shivam681992/)
* **LinkedIn:** [linkedin.com/in/shivam681992](https://linkedin.com/in/shivam681992)
