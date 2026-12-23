# STRATA Design Specification

STRATA is a single-node, filter-aware vector database core engineered in Java 25 for high-throughput similarity search with structured metadata filtering and log-structured durability.

---

## 1. Architecture Overview

STRATA's lean core is organized into two Gradle modules:

1. **`strata-core`**: Vector distance kernels (`VectorDistance` using `jdk.incubator.vector` over `float[]` and `MemorySegment`-vs-`MemorySegment`, plus `ScalarDistance` reference), 64-byte aligned FFM off-heap storage (`OffHeapMemorySegment`), vector indexes (`FlatIndex` exact scan, insert-only `HnswIndex`, and insert-only `PqFlatIndex` using `ProductQuantizer` and `KMeans` over contiguous off-heap storage), evaluation (`RecallMetrics` + JMH/report harnesses), and payload filtering (`Predicate`, `FilterEvaluator`).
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

- **Current Stage 2/3 Contract (`FlatIndex`, `HnswIndex`, and `PqFlatIndex`):** None of the three indexes is thread-safe (`FlatIndex` explicitly documents `"This implementation is not thread-safe"` with unsynchronized mutable fields `ids`, `vectors`, `idToSlot`, `capacity`, `size`, and `closed` and zero concurrent tests; `HnswIndex` and `PqFlatIndex` likewise hold mutable off-heap buffers and reusable query scratch arrays; trained `ProductQuantizer` codebooks are immutable). Concurrent reads or writes across threads are unsupported without external synchronization.
- **Planned Storage & Engine Model (Single Writer):** Mutations per collection will be serialized by a single writer to guarantee strictly increasing LSN ordering.
- **Planned Lock-Free Concurrent Readers:** Readers are planned to execute concurrently without blocking the writer by pinning an immutable manifest/segment epoch.
- **Planned Epoch Reclamation:** Old WAL segments and retired segment files will be unlinked only after all active reader epochs referencing them have finished.

---

## 6. Product Quantization & Compressed Index (Implemented)

STRATA compresses high-dimensional float vectors into compact byte codes using Product Quantization (Jegou, Douze, Schmid, IEEE TPAMI 2011) via `ProductQuantizer`, `KMeans`, and `PqFlatIndex` (Stage 3):

1. **Subspace Splitting & 8-Bit Constraint:** Given vector dimension $D$ and subvector count $M_{\text{pq}}$ (`1 <= subvectors <= dimension`, `dimension % subvectors == 0`), each vector splits into $M_{\text{pq}}$ contiguous sub-vectors of length $d_s = D / M_{\text{pq}}$. Stage 3 requires **`bitsPerCode == 8`** (`256` centroids per subspace, one byte per subvector, read unsigned via `b & 0xFF`). Other bit widths (such as 4-bit codes requiring nibble packing and SIMD shuffle LUTs) are rejected at training/construction because byte alignment keeps both off-heap storage (`M_pq` bytes/vector) and table lookups simple and fast.
2. **Independent Per-Subspace Lloyd $k$-Means:** `ProductQuantizer.train(float[][] sample, int subvectors, long seed)` (plus `train(sample, subvectors, bitsPerCode, seed)` enforcing `bitsPerCode == 8`, keeping the public API minimal so every public method has a caller) requires at least `256` sample vectors and trains `256` centroids per subspace using up to `25` Lloyd iterations (stopping early if zero assignments change, accumulating centroid coordinates in `double` before rounding back to `float`, and breaking centroid ties by lowest index). A root `SplittableRandom(seed)` splits a dedicated child stream per subspace (`SplittableRandom.split()`) so each subspace's initialization is independent of subspace order. Initial `256` centroids per subspace are chosen by distinct random selection (Fisher-Yates over deduplicated subspace vectors), avoiding $k$-means++'s upfront $256$-pass initialization scan while staying deterministic. If a subspace has fewer than `256` unique sub-vectors (even when full vectors are distinct), all unique sub-vectors become initial centroids and remaining slots pad deterministically (`u[k % uniqueCount]`), yielding exact zero distortion without empty-cluster splitting; when `uniqueCount >= 256` and an empty cluster occurs, the highest-residual point in any cluster of size `>= 2` (lowest sample index on tie) is deterministically split into the empty slot so SSE never increases.
3. **Immutable Quantizer API & Stub Replacement:** Removing the old un-trained 3-arg public constructor makes un-trained quantizers impossible to construct; only `ProductQuantizer.train(...)` produces an instance exposing `dimension()`, `subvectors()`, `encode(float[])`, zero-allocation `encodeInto(float[], MemorySegment, long)`, `decode(byte[])`, allocating `distanceTable(float[], DistanceFunction)` -> `float[subvectors * 256]`, and zero-allocation `distanceTableInto(float[], DistanceFunction, float[] outTable)`.
4. **Supported Distance Functions:**
   - **`EUCLIDEAN` (L2², gated):** Decomposes cleanly into $\sum_{m=0}^{M_{\text{pq}}-1} \|q^{(m)} - \mu_{m,c_m}\|_2^2$.
   - **`DOT_PRODUCT` (negated, sanity-tested):** Decomposes additively into $\sum_{m=0}^{M_{\text{pq}}-1} (-\langle q^{(m)}, \mu_{m,c_m}\rangle)$ for lower-is-closer ordering.
   - **`COSINE` (rejected):** Normalization couples all subspaces inside $\sqrt{\sum_m \|\mu_{m,c_m}\|_2^2}$, so cosine distance cannot be precomputed as an additive subspace table (`IllegalArgumentException` at both `PqFlatIndex` construction and `ProductQuantizer.distanceTable*` in Stage 3; callers may L2-normalize and use `DOT_PRODUCT`).
5. **`PqFlatIndex` Storage Modes & Failure-Safe Growth:** Implements `VectorIndex` as an insert-only index (duplicate `pointId` throws `IllegalArgumentException`, matching `HnswIndex`). Compressed codes live in a single 64-byte-aligned off-heap `OffHeapMemorySegment` (`capacity * subvectors` bytes, doubling capacity with `Arena.ofShared()` cleanup on copy/OOM failure). When `keepOriginals = true`, raw float vectors also reside off-heap (`capacity * dimension * 4` bytes) plus `queryScratch`.
   - **Memory & training cost at $D=128, M_{\text{pq}}=16$ (`K=256`):** Each vector's raw storage is `512 B`, whereas its PQ code is `16 B` (`32x` code compression; `1.6 MB` for `100k` vectors, `16 MB` for `1M` vectors). Codebook size is `256 * 128 * 4 B = 128 KiB` regardless of $M_{\text{pq}}$, and query LUT size is `16 * 256 * 4 B = 16 KiB`. Keeping originals adds `512 B`/vector (`51.2 MB` raw originals for `100k` / `512 MB` for `1M`, totaling `52.8 MB` / `528 MB` off-heap with codes) on top of on-heap `long[]` (`8 B`/vector) and `HashMap` tracking (`~40–56 MB` at `1M`, assumption). Approximate Lloyd training cost (assumption: `I = 25` iterations, `3` FLOPs/dim) is `I * N_train * 256 * D * 3`, or `245.76 GFLOPs` at `N_train = 100k` (`122.88 GFLOPs` at `50k`), invariant to $M_{\text{pq}}$.
6. **Asymmetric Distance Computation (ADC) & Exact Re-Ranking:** At query time, `PqFlatIndex` populates its index-owned `M_pq * 256` LUT once via `distanceTableInto`, scans stored codes via a **plain scalar lookup loop** (preferring sequential L1-cached float loads over AVX2 `VGATHERDPS` microcode), and maintains a bounded primitive max-heap (`min(size, topK)` when `keepOriginals = false`, or `min(size, max(topK, R))` with `DEFAULT_SHORTLIST_R = 100` when `keepOriginals = true`) without allocating `SearchResult` objects during the scan. With `keepOriginals = false`, results reflect approximate ADC top-`K` ordering (and explicit `search(query, topK, shortlistR)` rerank requests throw `IllegalStateException`). With `keepOriginals = true`, shortlisted `R` slots are scored with `VectorDistance` and sorted by `(score, pointId)` ascending.
7. **Concurrency & Determinism:** `PqFlatIndex` is single-owner and not thread-safe (index-owned LUT and heap scratch); trained `ProductQuantizer` codebooks are immutable after construction. All training, encoding, decoding, LUT construction, and ADC scans use pure scalar Java `float` arithmetic (no Vector API, no `Math.fma`), guaranteeing bit-identical codes across CPUs; only exact re-ranking touches SIMD `VectorDistance`.
8. **Stage 3 Gate Results (`SIFT1M 100k` prefix, `1,000` queries, `EUCLIDEAN`, `subvectors = 16`, `8`-bit, `keepOriginals = true`, `R = 100`, `FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread, `3` JVMs; see [benchmarks/results/stage3-pq.md](../benchmarks/results/stage3-pq.md)):**
   - **G1 Compression (`>= 16x`):** **PASS** — **`32.00x`** of the **code store only** (`1,600,000 B` stored codes vs `51,200,000 B` raw floats; `allocatedCodeBytes = 2,097,152 B` = `24.41x`, `codebookBytes = 131,072 B` = `29.58x` stored + codebook). With `keepOriginals = true`, `PqFlatIndex` also keeps the raw vectors off-heap (`51.2 MB` stored), so total memory is **not** reduced.
   - **G2 Accuracy (`Recall@10 >= 0.90`):** **PASS** — **`0.9909`** deterministic tie-aware `Recall@10` (`0.9909` plain).
   - **G3 Speed (`>= 1.0x` `FlatIndex`):** **PASS** — **roughly `1.5x` to `2.5x`** (per-run range `1.61x–2.43x`; `FlatIndex` varied `81–176` QPS across the `3` runs).
   - **Codes-only mode & single-JVM sweep (`SIFT1M 100k` prefix, `FlatIndex`-over-prefix reference, trained on `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread):** `keepOriginals = false` (`R = 0`) saves the raw vector memory, but `Recall@10` drops to `0.63` (`0.6256`) at `M_pq = 16` and `0.77` (`0.7655`) at `M_pq = 32`, and `M_pq = 32` codes-only is slower than `FlatIndex` (`0.86x`). Sweep speedups are from one single JVM run and are indicative only (for example, `M_pq = 16, R = 50` measuring below `R = 100` is single-run noise).
9. **Test Invariants (Verified):** Unsigned codes `[0, 255]`, bit-identical determinism for fixed seed/sample, monotone non-increasing Lloyd MSE per iteration (measured in `double`), scalar **ADC identity** within Higham's blocked-sum bound (`2 * gamma_{D-1} * sum(|t_d|)`), reconstruction error below global-mean baseline (measured on the test sample), `R2 > R1` shortlist recall monotonicity under `keepOriginals = true`, measured `Recall@10` on `N = 2,000, dim = 32, M_pq = 8` clustered data (`codesOnly >= 0.50`, `R = 50 >= 0.92`, `R = 100 >= 0.95` vs `FlatIndex` across seeds `{42, 123, 999}` in `PqFlatIndexTest`), and input-validation, bounds, centroid tie-breaking, and low-cardinality (`< 256` unique sub-vectors per subspace) edge cases across `ProductQuantizerTest` (`8` tests) and `PqFlatIndexTest` (`6` tests).
10. **Known Limitations:**
   - **Insert-only:** no `delete` or in-place updates in Stage 3.
   - **`COSINE` unsupported:** asymmetric distance decomposition requires additive subspace distances (`IllegalArgumentException` for `COSINE`).
   - **8-bit only:** `bitsPerCode` is fixed at `8` (`256` centroids per subspace).
   - **No IVF coarse quantizer:** query scan inspects every vector's PQ code linearly.
   - **Not thread-safe:** single-owner index with mutable off-heap buffers and reusable query scratch.
   - **Slow scalar training:** about `3–4` minutes for `100k` vectors (`157–199s` across the `3` gate runs at `M_pq = 16`, `247s` at `M_pq = 32`).
   - **Validation scope:** validated on `SIFT1M 100k` prefix only (`FlatIndex`-over-prefix reference, `-Xmx1g`, single thread, `256`-bit laptop); full `1M` against `sift_groundtruth.ivecs` was not run.
