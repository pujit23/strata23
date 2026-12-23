# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

A from-scratch, single-node, filter-aware vector database core written in Java 25 using the Java Vector API (`jdk.incubator.vector`) and Foreign Function & Memory (FFM) API.

Status: Stage 2 `HnswIndex` and Stage 3 `ProductQuantizer` / `KMeans` / `PqFlatIndex` are implemented and tested; durability (WAL) and typed filters remain planned.
CI runs on 512-bit vectors (observed in GitHub Actions log: `[SIMD] FloatVector.SPECIES_PREFERRED.vectorBitSize()=512`); local development and all benchmarks use 256-bit (AVX2).

- **Stage 2 HNSW Gate Results (`Recall@10 >= 0.95` and `>= 5x` `FlatIndex` QPS, `M = 16, efConstruction = 200, dim = 128, EUCLIDEAN`):**
  - **Uniform random `N = 100k` (`256`-bit laptop):** **FAIL** (best recall `0.67` at `efSearch = 256`, `~4x`).
  - **SIFT1M `100k` prefix (first `1,000` queries, `FlatIndex`-over-prefix reference, `256`-bit laptop, `-Xmx1g`):** **PASS** at `efSearch = 32` (`recall@10 = 0.9528`, speedup roughly `20x–60x` across `3` runs, QPS noisy). The `0.95` pass at `efSearch = 32` is narrow, and `efSearch = 64` gives `0.988`. Full `1M` was not run, and this `100k`-prefix reference is not the official `sift_groundtruth`.
  - **Clustered diagnostic (not a gate pass or general speedup):** Synthetic clustered data (`100` Gaussian clusters, `N = 100,000`) reached `~0.99` recall at `~35x` Flat QPS (`efSearch = 64`), showing the uniform-random miss is not an implementation bug; laptop run-to-run variation is large (`FlatIndex` ranged `112–188` QPS across Stage 2 runs).
- **Stage 3 Product Quantization Gate Results (`subvectors = 16`, `8`-bit, `keepOriginals = true`, `R = 100`, `dim = 128`, `EUCLIDEAN`, `SIFT1M 100k` prefix, `1,000` queries, `FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread, `3` JVMs):**
  - **G1 Compression (`>= 16x`):** **PASS** — **`32.00x`** of the **code store only** (`1.6 MB` codes vs `51.2 MB` raw floats; `allocatedCodeBytes = 2,097,152 B` = `24.41x`, `codebookBytes = 131,072 B` = `29.58x` stored + codebook). With `keepOriginals = true`, `PqFlatIndex` also keeps the raw vectors (`51.2 MB` stored), so total memory is not reduced.
  - **G2 Accuracy (`Recall@10 >= 0.90`):** **PASS** — **`0.9909`** deterministic tie-aware `Recall@10`.
  - **G3 Speed (`>= 1.0x` `FlatIndex`):** **PASS** — **roughly `1.5x` to `2.5x`** (per-run range `1.61x–2.43x`; `FlatIndex` varied `81–176` QPS across the `3` runs).
  - **Codes-only mode & single-JVM sweep (`SIFT1M 100k` prefix, `FlatIndex`-over-prefix reference, trained on `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread):** `keepOriginals = false` (`R = 0`) saves the raw vector memory, but recall drops to `0.63` (`0.6256`) at `M = 16` and `0.77` (`0.7655`) at `M = 32`, and `M = 32` codes-only is slower than `FlatIndex` (`0.86x`). Sweep speedups come from a single JVM run and are indicative only (for example, `M = 16, R = 50` measuring below `R = 100` is single-run noise).

---

## Repository Structure

```text
strata/
├── strata-core/      # Distance kernels, FlatIndex, HnswIndex, ProductQuantizer, PqFlatIndex, RecallMetrics, filters
├── strata-storage/   # WAL, segment, tombstone, and manifest contracts
├── benchmarks/       # Python generators plus Stage 1, Stage 2 & Stage 3 benchmark results
└── docs/             # Design spec, implementation status, and cleanup inventory
```

## What Is Implemented Today

- **SIMD Distance Kernels (`VectorDistance`, `ScalarDistance`):** Computes `EUCLIDEAN` (L2²), `COSINE`, and `DOT_PRODUCT` (negated) over `float[]` and `MemorySegment`-vs-`MemorySegment` FFM slices using `FloatVector` plus scalar tail, showing no measurable slowdown in `FlatIndex` A/B benchmarks (`VectorDistanceTest`, `DistancePropertiesTest`, `ScalarDifferentialTest`).
- **Off-Heap Exact Index (`FlatIndex`, `OffHeapMemorySegment`, `SearchResult`):** Contiguous 64-byte aligned FFM `MemorySegment` vector storage with doubling growth, `add`/upsert, swap-remove `delete(long)`, bounded max-heap search, and idempotent `close()` (`FlatIndexTest`, `SearchResultTest`).
- **HNSW Approximate Index (`HnswIndex`):** Insert-only multi-layer HNSW with off-heap vectors, on-heap adjacency lists, primitive binary heaps in `searchLayer`, and deterministic tie-breaking (`HnswIndexTest`). Known limits: `3` of `50` identical vectors reachable at `M0 = 8` (`2` returned in the tie test), insert passes only the closest candidate down a layer, determinism holds only for fixed seed/order/machine/JDK/vector width, not thread-safe, on-heap adjacency, no `delete`, validated on SIFT1M 100k prefix only, and mostly single-run `(M, efConstruction)` sweep (`n = 3` for `M = 16, efConstruction = 200`).
- **Product Quantization (`ProductQuantizer`, `KMeans`, `PqFlatIndex`):** Immutable 8-bit scalar per-subspace Lloyd k-means quantizer and compressed insert-only index storing codes off-heap with optional off-heap raw originals for exact re-ranking (`ProductQuantizerTest`, `PqFlatIndexTest`). Known limitations: insert-only, `COSINE` unsupported, 8-bit only, no IVF, not thread-safe, scalar training is slow (about `3–4` minutes for `100k` vectors), validated on `SIFT1M 100k` prefix only, full `1M` not run.
- **Evaluation & Benchmark Results (`RecallMetrics`, `FvecsReader`, `DistanceBenchmark`, `FlatIndexSearchBenchmark`, `RecallQpsReport`, `PqReport`):** `recallAtK` and tie-aware `recallAtKTieAware` (`RecallMetricsTest`), validated `.fvecs`/`.ivecs` reader (`FvecsReaderVerifier`), Stage 1 baseline in [benchmarks/results/stage1-baseline.md](benchmarks/results/stage1-baseline.md), Stage 2 results in [benchmarks/results/stage2-hnsw.md](benchmarks/results/stage2-hnsw.md), and Stage 3 PQ results in [benchmarks/results/stage3-pq.md](benchmarks/results/stage3-pq.md).
- **Filter Predicates (`Predicate`, `FilterEvaluator`):** Substring payload predicates (`FilterEvaluatorTest`).

## What Is Planned Next

- File-backed `WriteAheadLog` (`FileChannel.force(true)` + CRC32 + crash recovery replay), sealed `Segment`s, `TombstoneStore`, atomic `StorageManifest`, and typed JSON/AST filters (Stage 4).

See [docs/DESIGN.md](docs/DESIGN.md) for architecture and [docs/implementation-status.md](docs/implementation-status.md) for subsystem status (`253` passing unit/property/differential tests).

## Build & Test

```bash
./gradlew build test
./gradlew :strata-core:jmh
```
