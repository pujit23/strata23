# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

A from-scratch, single-node, filter-aware vector database engine written in Java 25 using the Java Vector API (`jdk.incubator.vector`) and Foreign Function & Memory (FFM) API.

---

## Repository Structure

```text
strata/
├── strata-core/      # Distance kernels, FlatIndex, filter predicates, HNSW & PQ scaffolds
├── strata-storage/   # WAL, segment, tombstone, and manifest contracts
├── benchmarks/       # Python synthetic vector & filtered JSONL dataset generators
└── docs/             # Design spec, implementation status, and cleanup inventory
```

## What Is Implemented Today

- **SIMD Distance Kernels (`VectorDistance`) & Scalar Reference (`ScalarDistance`):** Squared Euclidean (`EUCLIDEAN`), Cosine (`COSINE`), and negated Dot Product (`DOT_PRODUCT`) using `jdk.incubator.vector.FloatVector` with scalar tail loops. Verified across 13 dimensions (`1`–`1000`) by `ScalarDifferentialTest` and jqwik property tests (`DistancePropertiesTest`).
- **Exact Brute-Force Index (`FlatIndex`):** On-heap `FlatIndex` with upsert, bounded max-heap top-k search, deterministic `SearchResult` tie-breaking, and idempotent `close()`. Verified against an independent brute-force oracle across 2,000 vectors in `FlatIndexTest`.
- **Off-Heap Memory Wrapper (`OffHeapMemorySegment`):** Minimal FFM `Arena.ofShared()` / `MemorySegment` float buffer wrapper.
- **Filter Predicates (`Predicate`, `FilterEvaluator`):** Basic `alwaysTrue()` and `containsSubstring()` payload predicates.
- **Dataset Generators (`benchmarks/`):** NumPy unit-sphere vector generator (`datasets.py`) and JSONL filtered corpus generator (`generate_filtered.py`).

## What Is Planned Next

- Off-heap `MemorySegment` backing for `FlatIndex` and `delete()` support.
- Multi-layer `HnswIndex` graph construction/search and `ProductQuantizer` compression.
- File-backed `WriteAheadLog` (CRC32 + `FileChannel.force(true)` + crash recovery replay), sealed `Segment`s, `TombstoneStore`, and atomic `StorageManifest`.
- Typed JSON/AST metadata filtering and recall/QPS benchmark harness.

See [docs/DESIGN.md](docs/DESIGN.md) for the architecture and [docs/implementation-status.md](docs/implementation-status.md) for subsystem status.

## Build & Test

**Prerequisites:** JDK 25 (auto-provisioned via Gradle toolchain) and Python 3.10+ with `numpy` (only for `benchmarks/`).

```bash
# Build all modules and run unit/property/oracle tests
./gradlew build test
```
