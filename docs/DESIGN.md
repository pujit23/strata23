# STRATA Design Specification

STRATA is a single-node, filter-aware vector database core engineered in Java 25 for high-throughput similarity search with structured metadata filtering and log-structured durability.

---

## 1. Architecture Overview

STRATA's lean core is organized into two Gradle modules:

1. **`strata-core`**: Vector distance kernels (`VectorDistance` using `jdk.incubator.vector` over `float[]` and `MemorySegment`, plus `ScalarDistance` reference), 64-byte aligned FFM off-heap storage (`OffHeapMemorySegment`), vector indexes (`FlatIndex` using contiguous off-heap storage, plus fail-loud stubs for planned `HnswIndex` and `ProductQuantizer`), evaluation (`RecallMetrics` + JMH benchmarks), and payload filtering (`Predicate`, `FilterEvaluator`).
2. **`strata-storage`**: Log-structured durability contracts (`WriteAheadLog`, `WalRecord`, `Segment`, `TombstoneStore`, `StorageManifest`).

> **Note on Future Network / Service Layers:** Previous scaffolding for gRPC transport (`strata-engine`), including tested `RequestValidator` and `TenantContextInterceptor` (`x-tenant-id` metadata isolation), as well as the Fastify gateway (`service/`) and React UI (`console/`), is preserved in git tag `pre-cleanup` for restoration once the core engine and storage layer are complete.

---

## 2. Storage Engine & Durability (Planned)

- **Append-Only WAL:** All mutations (`UPSERT`, `DELETE`, `CHECKPOINT`) are planned to be appended to an active WAL and durably flushed (`FileChannel.force(true)`) before acknowledgment or reader visibility. Records will carry strictly monotonic LSNs and CRC32 checksums.
- **Sealed Segments:** Once an active mutable segment reaches its size threshold, it will be sealed into an immutable on-disk segment and tracked in `StorageManifest`.
- **Versioned Tombstones:** Deletes will not mutate sealed segments in place; they will record a versioned tombstone `(pointId, deletedAtLsn)`.
- **Epoch Visibility:** Readers are planned to pin a consistent LSN snapshot epoch, observing mutations `<= epoch` and ignoring tombstones `> epoch`.

---

## 3. HNSW Graph Index (Planned)

- **Layered Skip-List Graph:** Upper layers will provide coarse long-range routing; layer 0 will hold all indexed points with dense local connectivity.
- **Off-Heap Adjacency Storage:** Neighbor lists and vector blocks are designed to reside in FFM `MemorySegment` arenas to preserve cache locality and avoid GC pauses.
- **Tuning Parameters:** `M` (max bidirectional edges per layer), `efConstruction` (build-time beam width), and `efSearch` (query-time beam width).

---

## 4. Filter-Aware Search & Cost Model (Planned)

Combining vector search with structured metadata predicates will use three complementary execution strategies selected by filter selectivity $\sigma \in [0.0, 1.0]$, collection cardinality $N$, and target $K$:

1. **Pre-Filtering ($\sigma < 0.01$):** Evaluate metadata predicates first to obtain a small candidate set, then run exact SIMD distance scan over matching points.
2. **Post-Filtering ($\sigma > 0.80$):** Run HNSW beam search oversampled by $1 / \sigma$, then filter out non-matching candidates.
3. **Iterative Index Search ($0.01 \le \sigma \le 0.80$):** Traverse the HNSW graph while skipping non-matching nodes in the top-$K$ result heap but still using them as graph routing hops.

$$\text{Cost}_{\text{Exact}} = \sigma \cdot N \cdot C_{\text{dist}}$$
$$\text{Cost}_{\text{HNSW}} = efSearch \cdot \log(N) \cdot C_{\text{dist}} \cdot \max\left(1, \frac{1}{\sigma}\right)$$

---

## 5. Concurrency & Isolation Model (Planned)

- **Single Writer:** Mutations per collection will be serialized by a single writer to guarantee strictly increasing LSN ordering.
- **Lock-Free Concurrent Readers:** Readers are planned to execute concurrently without blocking the writer by pinning an immutable manifest/segment epoch.
- **Epoch Reclamation:** Old WAL segments and retired segment files will be unlinked only after all active reader epochs referencing them have finished.
