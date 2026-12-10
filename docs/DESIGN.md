# STRATA Design Specification

STRATA is a single-node, filter-aware vector database core engineered in Java 25 for high-throughput similarity search with structured metadata filtering and log-structured durability.

---

## 1. Architecture Overview

STRATA's lean core is organized into two Gradle modules:

1. **`strata-core`**: Vector distance kernels (`VectorDistance` using `jdk.incubator.vector` over `float[]` and `MemorySegment`-vs-`MemorySegment`, plus `ScalarDistance` reference), 64-byte aligned FFM off-heap storage (`OffHeapMemorySegment`), vector indexes (`FlatIndex` exact scan and insert-only `HnswIndex` over contiguous off-heap vector storage, plus fail-loud stub for planned `ProductQuantizer`), evaluation (`RecallMetrics` + JMH/report harnesses), and payload filtering (`Predicate`, `FilterEvaluator`).
2. **`strata-storage`**: Log-structured durability contracts (`WriteAheadLog`, `WalRecord`, `Segment`, `TombstoneStore`, `StorageManifest`).

> **Note on Future Network / Service Layers:** Previous scaffolding for gRPC transport (`strata-engine`), including tested `RequestValidator` and `TenantContextInterceptor` (`x-tenant-id` metadata isolation), as well as the Fastify gateway (`service/`) and React UI (`console/`), is preserved in git tag `pre-cleanup` for restoration once the core engine and storage layer are complete.

---

## 2. Storage Engine & Durability (Planned)

- **Append-Only WAL:** All mutations (`UPSERT`, `DELETE`, `CHECKPOINT`) are planned to be appended to an active WAL and durably flushed (`FileChannel.force(true)`) before acknowledgment or reader visibility. Records will carry strictly monotonic LSNs and CRC32 checksums.
- **Sealed Segments:** Once an active mutable segment reaches its size threshold, it will be sealed into an immutable on-disk segment and tracked in `StorageManifest`.
- **Versioned Tombstones:** Deletes will not mutate sealed segments in place; they will record a versioned tombstone `(pointId, deletedAtLsn)`.
- **Epoch Visibility:** Readers are planned to pin a consistent LSN snapshot epoch, observing mutations `<= epoch` and ignoring tombstones `> epoch`.

---

## 3. HNSW Graph Index (Implemented)

STRATA's approximate nearest-neighbor index implements Hierarchical Navigable Small World (HNSW, Malkov & Yashunin, arXiv:1603.09320) for approximate search that does not scan every vector:

- **Stage 2 Benchmark Gate Results (`M = 16, efConstruction = 200, N = 100,000, dim = 128, EUCLIDEAN`, `256`-bit laptop):**
  - **Uniform random `N = 100k`:** **FAIL.** Not met at any `efSearch` in `{16, 32, 64, 128, 256}` on synthetic uniform random data (best recall `0.67` at `efSearch = 256`, `~4x`).
  - **SIFT1M `100k` prefix (first `1,000` queries, `FlatIndex`-over-prefix reference, `256`-bit laptop, `-Xmx1g`):** **PASS** at `efSearch = 32` (`recall@10 = 0.9528`, speedup roughly `20x–60x` across `3` runs, QPS noisy). The `0.95` pass at `efSearch = 32` is narrow, and `efSearch = 64` gives `0.988`. **Full `1M` was not run**, and this `FlatIndex`-over-prefix reference is **not** the official `sift_groundtruth`.
  - **Synthetic clustered diagnostic (`100` Gaussian clusters, `N = 100,000, dim = 128`):** reached `~0.99` recall@10 at `~35x` `FlatIndex` QPS (`efSearch = 64`), showing the uniform-random miss is due to unstructured `128d` random distances rather than an implementation bug (not a gate pass or general speedup). Single-laptop run-to-run variation was large (`FlatIndex` QPS ranged `112–188` across Stage 2 runs). Full tables appear in [benchmarks/results/stage2-hnsw.md](../benchmarks/results/stage2-hnsw.md).
- **Layered Skip-List Graph:** Each inserted point gets dense internal ID `0..N-1` (mapping via `long[]` and `Map<Long, Integer>` to its external `long pointId`) and a level `L` drawn from `SplittableRandom(seed)` with multiplier `mL = 1 / ln(M)` (`MAX_LEVEL = 16`, clamping `u = Math.max(Double.MIN_VALUE, draw)`). Callers pass `M` (`16` in `RecallQpsReport`) explicitly; upper layers (`1..maxLevel`) shrink overfull adjacency lists down to `M` neighbors per node, while layer `0` allows up to `M0 = 2 * M` (`32` at `M = 16`) when shrinking reverse edges. Determinism (identical levels, links, and search results) holds only for the same seed, insertion order, machine, JDK, and vector width.
- **Hybrid Storage Layout (Stage 2):** Vector payloads live off-heap in one contiguous 64-byte aligned `OffHeapMemorySegment` (grown by doubling with failure-safe copy), matching `FlatIndex`. In Stage 2, **graph adjacency lists are stored on-heap** (`int[]` neighbor lists per node per layer plus degree counts) for simplicity and clear invariant checking; off-heap adjacency is deferred unless future profiling warrants it.
- **Distance Kernels & Insert-Only Semantics:** Segment distance kernels (`VectorDistance`) compare `MemorySegment` slices directly (`MemorySegment`-vs-`MemorySegment`), with queries copied once per `search` into a reusable single-vector `queryScratch` segment and no measurable slowdown on `FlatIndex` A/B benchmarks. `HnswIndex` is insert-only in Stage 2: adding a duplicate `pointId` throws `IllegalArgumentException` (updates and `delete` tombstones are planned for Stage 4).
- **Algorithms (arXiv:1603.09320):**
  1. **Insert (Algorithm 1):** Greedily walk down from `entryPoint` (`ef = 1`) from `maxLevel` to `L + 1`. From `min(L, maxLevel)` down to `0`, run `SEARCH-LAYER` (`efConstruction`, `200` in `RecallQpsReport`), pick up to `M` diverse neighbors on every layer (including layer 0) with `SELECT-NEIGHBORS-HEURISTIC` (`keepPrunedConnections = false` — keeping candidates strictly closer to the node than to already-selected neighbors), add bidirectional edges, pass only the single closest candidate to the next layer down (a deliberate simplification of Algorithm 1 in arXiv:1603.09320, which passes all of `W`), and shrink overfull neighbor lists (`M0` on layer `0`, `M` on upper layers) with the same heuristic.
  2. **Search-Layer & K-NN Search (Algorithms 2 & 5):** Greedily step from `entryPoint` through upper layers `maxLevel..1` (`ef = 1`), then run beam search on layer `0` with `ef = max(efSearch, topK)` (default `efSearch = 64`). Track visited nodes via an epoch-stamped `int[] visitedEpoch` (resetting safely at `Integer.MAX_VALUE`), explore candidates and maintain top results in reusable primitive binary heaps (`candN`/`candD`, `resN`/`resD`) with in-place heapsort extraction sorted by `(score, pointId)` ascending.
- **Known Limitations:**
  - Single-owner / **not thread-safe** in Stage 2 (mutable off-heap storage, on-heap adjacency, `visitedEpoch[]`, `queryScratch`, and primitive heap scratch arrays).
  - **Insert-only (no `delete`):** `delete` and updates are deferred to Stage 4 tombstones.
  - **On-heap adjacency:** neighbor lists reside on the Java heap in Stage 2.
  - **Algorithm 1 simplification:** insert passes only the single closest candidate down a layer rather than all of `W`.
  - **Duplicate vectors:** under strict Algorithm 4 (`<` with `keepPrunedConnections = false`), inserting `> M0 + 1` identical vectors collapses hub reverse lists (`3` of `50` identical vectors reachable from `entryPoint` at `M0 = 8`; `2` returned in the tie-aware test).
  - **Determinism scope:** guaranteed only for the same seed, insertion order, machine, JDK, and vector width.
  - **Validation scope:** validated on SIFT1M 100k prefix only (`FlatIndex`-over-prefix reference, `-Xmx1g`; full `1M` with `sift_groundtruth` was not run). Synthetic uniform and clustered suites also ran (`M in {8, 16, 32} x efConstruction in {100, 200}` sweep is single-run except `(16, 200)` with `n = 3`).
  - **Non-metric `DOT_PRODUCT`:** negated dot product can be negative and yield weaker recall than `EUCLIDEAN` or `COSINE`.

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

- **Current Stage 2 Contract (`FlatIndex` and `HnswIndex`):** Neither index is thread-safe in Stage 2 (`FlatIndex` explicitly documents `"This implementation is not thread-safe"` with unsynchronized mutable fields `ids`, `vectors`, `idToSlot`, `capacity`, `size`, and `closed` and zero concurrent tests; `HnswIndex` likewise holds mutable off-heap vector storage, on-heap adjacency arrays, `visitedEpoch[]`, reusable heap scratch arrays `candN`/`candD`/`resN`/`resD`, and `queryScratch`). Concurrent reads or writes across threads are unsupported without external synchronization.
- **Planned Storage & Engine Model (Single Writer):** Mutations per collection will be serialized by a single writer to guarantee strictly increasing LSN ordering.
- **Planned Lock-Free Concurrent Readers:** Readers are planned to execute concurrently without blocking the writer by pinning an immutable manifest/segment epoch.
- **Planned Epoch Reclamation:** Old WAL segments and retired segment files will be unlinked only after all active reader epochs referencing them have finished.
