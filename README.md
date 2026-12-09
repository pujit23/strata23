# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

A from-scratch, single-node, filter-aware vector database core written in Java 25 using the Java Vector API (`jdk.incubator.vector`) and Foreign Function & Memory (FFM) API.

Status: Stage 2 `HnswIndex` is implemented and invariant/recall tested, while PQ, durability (WAL), and typed filters remain planned. **Important:** The Stage 2 performance gate (`Recall@10 >= 0.95` and `>= 5x` `FlatIndex` QPS at `N = 100,000, dim = 128, EUCLIDEAN`) **FAILED** on synthetic uniform random data (best `0.67` recall at `efSearch = 256`, `4.22x` Flat QPS); `HnswIndex` is therefore **not** claimed to meet the gate. A separate labeled diagnostic on synthetic clustered data (`100` Gaussian clusters, `N = 100,000, dim = 128`, not SIFT-1M)—indicating the uniform-random miss is not an implementation bug (not a gate pass or general speedup)—reached `~0.99` recall at `~35x` Flat QPS (`efSearch = 64`), with large laptop run-to-run variation (`FlatIndex` ranged `140–185` QPS on the same code).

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
- **HNSW Approximate Index (`HnswIndex`):** Insert-only multi-layer HNSW with off-heap vectors, on-heap adjacency lists, primitive binary heaps in `searchLayer`, and deterministic tie-breaking (`HnswIndexTest`). Known limits: `3` of `50` identical vectors reachable at `M0 = 8` (`2` returned in the tie test), insert passes only the closest candidate down a layer, determinism holds only for fixed seed/order/machine/JDK/vector width, not thread-safe, on-heap adjacency, no `delete`, and no SIFT-1M validation.
- **Evaluation & Benchmark Results (`RecallMetrics`, `DistanceBenchmark`, `FlatIndexSearchBenchmark`, `RecallQpsReport`):** `recallAtK` and tie-aware `recallAtKTieAware` (`RecallMetricsTest`), Stage 1 baseline in [benchmarks/results/stage1-baseline.md](benchmarks/results/stage1-baseline.md), and Stage 2 HNSW measurements (including single-run `M` sweep and failure analysis) in [benchmarks/results/stage2-hnsw.md](benchmarks/results/stage2-hnsw.md).
- **Filter Predicates & Stubs (`Predicate`, `FilterEvaluator`, `ProductQuantizer`):** Substring payload predicates (`FilterEvaluatorTest`) and fail-loud Stage 3 `ProductQuantizer` stub (`ProductQuantizerTest`).

## What Is Planned Next

- `ProductQuantizer` vector compression (Stage 3), file-backed `WriteAheadLog` (`FileChannel.force(true)` + CRC32 + crash recovery replay), sealed `Segment`s, `TombstoneStore`, atomic `StorageManifest`, and typed JSON/AST filters (Stage 4).

See [docs/DESIGN.md](docs/DESIGN.md) for architecture and [docs/implementation-status.md](docs/implementation-status.md) for subsystem status (`240` passing unit/property/differential tests).

## Build & Test

```bash
./gradlew build test
./gradlew :strata-core:jmh
```
