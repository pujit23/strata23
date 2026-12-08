# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

A from-scratch, single-node, filter-aware vector database engine written in Java 25 using the Java Vector API (`jdk.incubator.vector`) and Foreign Function & Memory (FFM) API.

Status: early stage. Exact (flat) search and SIMD kernels work and are tested. HNSW is in progress. PQ, durability (WAL) and typed filters are not built yet.

---

## Repository Structure

```text
strata/
├── strata-core/      # Distance kernels, off-heap FlatIndex, RecallMetrics, filters, HNSW & PQ stubs
├── strata-storage/   # WAL, segment, tombstone, and manifest contracts
├── benchmarks/       # Python dataset generators & Stage 1 JMH baseline results
└── docs/             # Design spec, implementation status, and cleanup inventory
```

## What Is Implemented Today

- **SIMD Distance Kernels (`VectorDistance`, `ScalarDistance`):** `VectorDistance` computes `EUCLIDEAN` (L2²), `COSINE`, and `DOT_PRODUCT` (negated) over `float[]` and FFM `MemorySegment` slices using `FloatVector` plus scalar tail, validated against scalar `ScalarDistance` (`VectorDistanceTest`, `DistancePropertiesTest`, `ScalarDifferentialTest`).
- **Off-Heap Exact Index (`FlatIndex`, `OffHeapMemorySegment`, `SearchResult`):** Contiguous 64-byte aligned FFM `MemorySegment` vector storage with doubling growth, `add`/upsert, swap-remove `delete(long)`, bounded max-heap top-k search, and idempotent `close()` (`FlatIndexTest`, `SearchResultTest`).
- **Evaluation & JMH Baseline (`RecallMetrics`, `DistanceBenchmark`, `FlatIndexSearchBenchmark`):** `RecallMetrics.recallAtK` (`RecallMetricsTest`) and Stage 1 JMH benchmarks with recorded results (`-Xmx1g`) in [benchmarks/results/stage1-baseline.md](benchmarks/results/stage1-baseline.md).
- **Filter Predicates (`Predicate`, `FilterEvaluator`):** Basic `alwaysTrue()` and `containsSubstring()` payload predicates (`FilterEvaluatorTest`).
- **Fail-Loud Scaffolds & Dataset Generators:** `HnswIndex` and `ProductQuantizer` throw `UnsupportedOperationException` (`HnswIndexTest`, `ProductQuantizerTest`); `benchmarks/datasets.py` and `generate_filtered.py` generate synthetic corpora.

## What Is Planned Next

- Multi-layer `HnswIndex` graph construction/search (Stage 2) and `ProductQuantizer` compression (Stage 3).
- File-backed `WriteAheadLog` (`FileChannel.force(true)` + CRC32 + crash recovery replay), sealed `Segment`s, `TombstoneStore`, atomic `StorageManifest`, and typed JSON/AST filters (Stage 4).

See [docs/DESIGN.md](docs/DESIGN.md) for architecture and [docs/implementation-status.md](docs/implementation-status.md) for subsystem status.

## Build & Test

**Prerequisites:** JDK 25 (auto-provisioned via Gradle toolchain) and Python 3.10+ with `numpy` (only for `benchmarks/`).

```bash
./gradlew build test
./gradlew :strata-core:jmh
```
