# STRATA Implementation Status (`v0.1.0`)

This document records the verified implementation status of every subsystem currently in the repository.

Status labels:
- **Implemented / Tested**: Working logic verified by automated unit, differential, property-based (jqwik), or oracle tests.
- **Partial**: Subset implemented; missing planned capabilities noted explicitly.
- **Contract Only / Stub**: Interfaces, records, or `UnsupportedOperationException` placeholders without runtime implementation yet.

---

## Subsystem Status Matrix

| Subsystem | Module | Status | Notes |
|---|---|---|---|
| **Gradle Multi-Module Build & CI** | Root / `.github/workflows/ci.yml` | **Implemented / Tested** | Gradle 9.1.0, Java 25 toolchain, `--add-modules jdk.incubator.vector`, `--enable-native-access=ALL-UNNAMED`. |
| **Vector Distance Kernels** | `strata-core` (`VectorDistance`, `ScalarDistance`) | **Implemented / Tested** | L2², Cosine, negated Dot Product over `float[]` and FFM `MemorySegment`. 156 differential + 5 edge-case (`ScalarDifferentialTest`) + 7 unit (`VectorDistanceTest`) + 4 jqwik property tests (`DistancePropertiesTest`) pass. |
| **Search Result Ordering** | `strata-core` (`SearchResult`) | **Implemented / Tested** | Ascending distance score, tie-breaking by ascending `pointId`. 3 tests pass (`SearchResultTest`). |
| **Off-Heap FFM Wrapper** | `strata-core` (`OffHeapMemorySegment`) | **Implemented / Tested** | Shared `Arena` with 64-byte alignment, bulk `MemorySegment.copy` helpers, idempotent `close()`, and constructor allocation-failure cleanup (normal allocation/access and `FlatIndex` lifecycle exercised in `VectorDistanceTest`, `ScalarDifferentialTest`, and `FlatIndexTest`). |
| **Exact Flat Index** | `strata-core` (`FlatIndex`) | **Implemented / Tested** | Contiguous off-heap `OffHeapMemorySegment` storage, doubling growth, `add`/upsert, swap-remove `delete(long)`, max-heap top-k search, idempotent `close()` (`FlatIndexTest`: 31 tests). |
| **Recall Evaluation & JMH Baseline** | `strata-core` (`RecallMetrics`, `DistanceBenchmark`, `FlatIndexSearchBenchmark`) | **Implemented / Tested** | `recallAtK` verified by 7 unit tests (`RecallMetricsTest`); JMH baseline (`-Xmx1g`) + WP3 A/B comparison recorded in `benchmarks/results/stage1-baseline.md`. |
| **Filter Predicates** | `strata-core` (`Predicate`, `FilterEvaluator`) | **Partial** | `alwaysTrue()` and `containsSubstring()` implemented (2 tests pass in `FilterEvaluatorTest`). Typed JSON AST & bitset index (`TODO(stage-4)`) pending. |
| **HNSW Index** | `strata-core` (`HnswIndex`) | **Contract Only / Stub** | `size()` returns `0`; `add` and both `search` overloads throw `UnsupportedOperationException` (`HnswIndexTest`: 4 tests). Planned for Stage 2. |
| **Product Quantizer** | `strata-core` (`ProductQuantizer`) | **Contract Only / Stub** | `encode()` throws `UnsupportedOperationException` (`ProductQuantizerTest`: 1 test). Planned for Stage 3. |
| **Write-Ahead Log (WAL)** | `strata-storage` (`WriteAheadLog`, `WalRecord`, `WalRecordType`) | **Contract Only / Stub** | `WalRecord` validation tested (2 tests in `WalRecordTest`). File persistence, CRC32 checksums, `force(true)`, and `replay()` pending. |
| **Segments, Tombstones, Manifest** | `strata-storage` (`Segment`, `TombstoneStore`, `StorageManifest`) | **Contract Only / Stub** | Interfaces and metadata record defined; runtime implementations pending. |
| **Dataset Generators** | `benchmarks/` (`datasets.py`, `generate_filtered.py`) | **Implemented** | Generates synthetic normalized vectors and structured JSONL payloads. |
