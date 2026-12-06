# STRATA Implementation Status (`v0.1.0`)

This document records the verified implementation status of every subsystem currently in the repository.

Status labels:
- **Implemented / Tested**: Working logic verified by automated unit, differential, property-based (jqwik), or oracle tests.
- **Partial**: Subset implemented; missing planned capabilities noted explicitly.
- **Contract Only / Stub**: Interfaces, records, or `TODO` placeholders without runtime implementation yet.

---

## Subsystem Status Matrix

| Subsystem | Module | Status | Notes |
|---|---|---|---|
| **Gradle Multi-Module Build & CI** | Root / `.github/workflows/ci.yml` | **Implemented / Tested** | Gradle 9.1.0, Java 25 toolchain, `--add-modules jdk.incubator.vector`, `--enable-native-access=ALL-UNNAMED`. |
| **Vector Distance Kernels** | `strata-core` (`VectorDistance`, `ScalarDistance`) | **Implemented / Tested** | L2², Cosine, negated Dot Product. 82 differential + 7 unit + 4 jqwik property tests pass. |
| **Search Result Ordering** | `strata-core` (`SearchResult`) | **Implemented / Tested** | Ascending distance score, tie-breaking by ascending `pointId`. 3 tests pass. |
| **Exact Flat Index** | `strata-core` (`FlatIndex`) | **Implemented / Tested** | On-heap storage + max-heap top-k verified by 19 oracle/behavior tests. Off-heap `MemorySegment` backing (`TODO(phase-1b)`) and `delete()` pending. |
| **Off-Heap FFM Wrapper** | `strata-core` (`OffHeapMemorySegment`) | **Partial** | `Arena.ofShared()` float get/set tested (`VectorDistanceTest`). Bulk ops and alignment helpers pending. |
| **Filter Predicates** | `strata-core` (`Predicate`, `FilterEvaluator`) | **Partial** | `alwaysTrue()` and `containsSubstring()` implemented (2 tests pass). Typed JSON AST & bitset index (`TODO(phase-4)`) pending. |
| **HNSW Index** | `strata-core` (`HnswIndex`) | **Contract Only / Stub** | Scaffolded (`TODO(phase-2)`); returns `0` / empty list. |
| **Product Quantizer** | `strata-core` (`ProductQuantizer`) | **Contract Only / Stub** | Scaffolded (`TODO(phase-3)`); `encode()` returns zeroed byte array. |
| **Write-Ahead Log (WAL)** | `strata-storage` (`WriteAheadLog`, `WalRecord`, `WalRecordType`) | **Contract Only / Stub** | `WalRecord` validation tested (2 tests). File persistence, CRC32 checksums, `force(true)`, and `replay()` pending. |
| **Segments, Tombstones, Manifest** | `strata-storage` (`Segment`, `TombstoneStore`, `StorageManifest`) | **Contract Only / Stub** | Interfaces and metadata record defined; runtime implementations pending. |
| **Dataset Generators** | `benchmarks/` (`datasets.py`, `generate_filtered.py`) | **Implemented** | Generates synthetic normalized vectors and structured JSONL payloads. Recall/QPS runner pending. |
