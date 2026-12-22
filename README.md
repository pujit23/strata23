# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

A from-scratch, single-node, filter-aware vector database core written in Java 25 using the Java Vector API (`jdk.incubator.vector`) and Foreign Function & Memory (FFM) API.

Status: Stage 2 `HnswIndex` is implemented and invariant/recall tested, while PQ, durability (WAL), and typed filters remain planned.
CI runs on 512-bit vectors (observed in GitHub Actions log: `[SIMD] FloatVector.SPECIES_PREFERRED.vectorBitSize()=512`); local development and all benchmarks use 256-bit (AVX2).

- **Gate Results (`Recall@10 >= 0.95` and `>= 5x` `FlatIndex` QPS, `M = 16, efConstruction = 200, dim = 128, EUCLIDEAN`):**
  - **Uniform random `N = 100k`:** **FAIL** (best recall `0.67` at `efSearch = 256`, `~4x`).
  - **SIFT1M `100k` prefix (first `1,000` queries, `FlatIndex`-over-prefix reference, `256`-bit laptop, `-Xmx1g`):** **PASS** at `efSearch = 32` (`recall@10 = 0.9528`, speedup roughly `20x–60x` across `3` runs, QPS noisy). The `0.95` pass at `efSearch = 32` is narrow, and `efSearch = 64` gives `0.988`. Full `1M` was not run, and this `100k`-prefix reference is not the official `sift_groundtruth`.
  - **Clustered diagnostic (not a gate pass or general speedup):** Synthetic clustered data (`100` Gaussian clusters, `N = 100,000`) reached `~0.99` recall at `~35x` Flat QPS (`efSearch = 64`), showing the uniform-random miss is not an implementation bug; laptop run-to-run variation is large (`FlatIndex` ranged `112–188` QPS across Stage 2 runs).

---

## Repository Structure

```text
strata/
├── strata-core/      # Distance kernels, off-heap FlatIndex & HnswIndex, RecallMetrics, filters, PQ stub
├── strata-storage/   # WAL, segment, tombstone, and manifest contracts
├── benchmarks/       # Python generators plus Stage 1 & Stage 2 benchmark results
└── docs/             # Design spec, implementation status, and cleanup inventory
```

## What Is Implemented Today

- **SIMD Distance Kernels (`VectorDistance`, `ScalarDistance`):** Computes `EUCLIDEAN` (L2²), `COSINE`, and `DOT_PRODUCT` (negated) over `float[]` and `MemorySegment`-vs-`MemorySegment` FFM slices using `FloatVector` plus scalar tail, showing no measurable slowdown in `FlatIndex` A/B benchmarks (`VectorDistanceTest`, `DistancePropertiesTest`, `ScalarDifferentialTest`).
- **Off-Heap Exact Index (`FlatIndex`, `OffHeapMemorySegment`, `SearchResult`):** Contiguous 64-byte aligned FFM `MemorySegment` vector storage with doubling growth, `add`/upsert, swap-remove `delete(long)`, bounded max-heap search, and idempotent `close()` (`FlatIndexTest`, `SearchResultTest`).
- **HNSW Approximate Index (`HnswIndex`):** Insert-only multi-layer HNSW with off-heap vectors, on-heap adjacency lists, primitive binary heaps in `searchLayer`, and deterministic tie-breaking (`HnswIndexTest`). Known limits: `3` of `50` identical vectors reachable at `M0 = 8` (`2` returned in the tie test), insert passes only the closest candidate down a layer, determinism holds only for fixed seed/order/machine/JDK/vector width, not thread-safe, on-heap adjacency, no `delete`, validated on SIFT1M 100k prefix only, and mostly single-run `(M, efConstruction)` sweep (`n = 3` for `M = 16, efConstruction = 200`).
- **Evaluation & Benchmark Results (`RecallMetrics`, `FvecsReader`, `DistanceBenchmark`, `FlatIndexSearchBenchmark`, `RecallQpsReport`):** `recallAtK` and tie-aware `recallAtKTieAware` (`RecallMetricsTest`), validated `.fvecs`/`.ivecs` reader (`FvecsReaderVerifier`), Stage 1 baseline in [benchmarks/results/stage1-baseline.md](benchmarks/results/stage1-baseline.md), and Stage 2 uniform, clustered, and SIFT1M `100k` measurements in [benchmarks/results/stage2-hnsw.md](benchmarks/results/stage2-hnsw.md).
- **Filter Predicates & Stubs (`Predicate`, `FilterEvaluator`, `ProductQuantizer`):** Substring payload predicates (`FilterEvaluatorTest`) and fail-loud Stage 3 `ProductQuantizer` stub (`ProductQuantizerTest`).

## What Is Planned Next

- `ProductQuantizer` vector compression (Stage 3), file-backed `WriteAheadLog` (`FileChannel.force(true)` + CRC32 + crash recovery replay), sealed `Segment`s, `TombstoneStore`, atomic `StorageManifest`, and typed JSON/AST filters (Stage 4).

See [docs/DESIGN.md](docs/DESIGN.md) for architecture and [docs/implementation-status.md](docs/implementation-status.md) for subsystem status (`240` passing unit/property/differential tests).

## Build & Test

```bash
./gradlew build test
./gradlew :strata-core:jmh
```
