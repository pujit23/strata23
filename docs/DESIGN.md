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

## 3. HNSW Graph Index (In progress)

STRATA's approximate nearest-neighbor index implements Hierarchical Navigable Small World (HNSW, Malkov & Yashunin, arXiv:1603.09320) for approximate search that does not scan every vector:

- **Layered Skip-List Graph:** Each inserted point gets dense internal ID `0..N-1` (mapping via `long[]` and `Map<Long, Integer>` to its external `long pointId`) and a level `L` drawn deterministically from `SplittableRandom(seed)` with multiplier `mL = 1 / ln(M)` (`MAX_LEVEL = 16`, clamping `u = Math.max(Double.MIN_VALUE, draw)`). Upper layers (`1..maxLevel`) shrink overfull adjacency lists down to `M` neighbors per node (default `16`), while layer `0` allows up to `M0 = 2 * M` neighbors per node (default `32`) when shrinking reverse edges. Determinism (identical levels, links, and search results) holds for a fixed seed, insertion order, machine, JDK, and vector width.
- **Hybrid Storage Layout (Stage 2):** Vector payloads live off-heap in one contiguous 64-byte aligned `OffHeapMemorySegment` (grown by doubling with failure-safe copy), matching `FlatIndex`. In Stage 2, **graph adjacency lists are stored on-heap** (`int[]` neighbor lists per node per layer plus degree counts) for simplicity and clear invariant checking; off-heap adjacency is deferred unless profiling shows GC or memory-locality pressure warrants it.
- **Distance Kernels & Insert-Only Semantics:** Segment distance kernels (`VectorDistance`) operate directly on `MemorySegment` slices (planned Option A generalization to segment-vs-segment comparisons so HNSW node-to-node links avoid copying vectors to temporary `float[]` arrays, while queries are copied once per search into a reusable single-vector scratch segment). `HnswIndex` is insert-only in Stage 2: adding a duplicate `pointId` throws `IllegalArgumentException` (in-place updates and tombstones are planned for Stage 4).
- **Algorithms (arXiv:1603.09320):**
  1. **Insert (Algorithm 1):** Greedily walk down from `entryPoint` (`ef = 1`) from `maxLevel` to `L + 1`. From `min(L, maxLevel)` down to `0`, run `SEARCH-LAYER` (`efConstruction`, default `200`), pick up to `M` diverse neighbors on every layer (including layer 0) with `SELECT-NEIGHBORS-HEURISTIC` (`keepPrunedConnections = false` — preferring neighbors closer to the node than to already-selected neighbors), add bidirectional edges, pass only the single closest candidate to the next layer down (a deliberate simplification of Algorithm 1 in arXiv:1603.09320, which passes all of `W`), and when an existing neighbor's list exceeds its layer cap (`M0` on layer `0`, `M` on upper layers), shrink that neighbor's list with the same heuristic.
  2. **Search-Layer & K-NN Search (Algorithms 2 & 5):** Starting from `entryPoint`, greedily step through upper layers `maxLevel..1` (`ef = 1`), then run beam search on layer `0` with `ef = max(efSearch, topK)` (default `efSearch = 64`). Track visited nodes with a reusable epoch-stamped `int[]` (resetting safely on `Integer.MAX_VALUE`), explore candidates in ascending `(distance, pointId)` order via a min-heap, maintain top candidates in a max-heap, and sort final results by `SearchResult` ordering (`score` ascending, `pointId` ascending).
- **Known Limitations:** Single-owner / non-thread-safe in Stage 2 (shared mutable graph, `visitedEpoch[]`, and scratch segment); insert-only (`delete` deferred to Stage 4); on-heap adjacency lists; under strict Algorithm 4 (`<` with `keepPrunedConnections = false`), inserting more than `M0 + 1` identical vectors collapses hub reverse lists to a single survivor during shrinking, which can leave duplicate nodes with no incoming links and unreachable from `entryPoint`; negated `DOT_PRODUCT` is non-metric and can yield weaker HNSW recall than `EUCLIDEAN` or `COSINE`.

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

- **Current Stage 2 Contract (`FlatIndex` and `HnswIndex`):** Neither index is thread-safe in Stage 2 (`FlatIndex` explicitly documents `"This implementation is not thread-safe"` with unsynchronized mutable fields `ids`, `vectors`, `idToSlot`, `capacity`, `size`, and `closed` and zero concurrent tests; `HnswIndex` likewise holds mutable off-heap vector storage, on-heap adjacency arrays, a reusable `visitedEpoch[]`, and a per-index query scratch segment). Concurrent reads or writes across threads are unsupported without external synchronization.
- **Planned Storage & Engine Model (Single Writer):** Mutations per collection will be serialized by a single writer to guarantee strictly increasing LSN ordering.
- **Planned Lock-Free Concurrent Readers:** Readers are planned to execute concurrently without blocking the writer by pinning an immutable manifest/segment epoch.
- **Planned Epoch Reclamation:** Old WAL segments and retired segment files will be unlinked only after all active reader epochs referencing them have finished.
