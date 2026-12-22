# STRATA Implementation Status (`v0.1.0`)

This document records the verified implementation status of every subsystem currently in the repository (`240` passing tests total across `strata-core` and `strata-storage`).

Status labels:
- **Implemented / Tested**: Working logic verified by automated unit, differential, property-based (jqwik), or oracle tests.
- **Partial**: Subset implemented; missing planned capabilities noted explicitly.
- **Contract Only / Stub**: Interfaces, records, or `UnsupportedOperationException` placeholders without runtime implementation yet.

> **Stage 2 Performance Gate Results (`M = 16, efConstruction = 200, dim = 128, EUCLIDEAN`, `256`-bit laptop):**
> - **Uniform random `N = 100k`:** **FAIL** (best recall `0.67` at `efSearch = 256`, `~4x`).
> - **SIFT1M `100k` prefix (first `1,000` queries, `FlatIndex`-over-prefix reference, `256`-bit laptop, `-Xmx1g`):** **PASS** at `efSearch = 32` (`recall@10 = 0.9528`, speedup roughly `20x–60x` across `3` runs, QPS noisy). The `0.95` pass at `efSearch = 32` is narrow, and `efSearch = 64` gives `0.988`. Full `1M` was not run, and this `100k`-prefix reference is not the official `sift_groundtruth`.
> - **Diagnostic & variance:** A labeled diagnostic on synthetic clustered data (`100` Gaussian clusters, `N = 100,000`)—indicating the uniform-random miss is not an implementation bug (not a gate pass or general speedup)—reached `~0.99` recall at `~35x` Flat QPS (`efSearch = 64`), with large laptop run-to-run variation (`FlatIndex` ranged `112–188` QPS across Stage 2 runs) and mostly single-run `(M, efConstruction)` sweeps. See [benchmarks/results/stage2-hnsw.md](../benchmarks/results/stage2-hnsw.md).

---

## Subsystem Status Matrix

| Subsystem | Module | Status | Notes |
|---|---|---|---|
| **Gradle Multi-Module Build & CI** | Root / `.github/workflows/ci.yml` | **Implemented / Tested** | Gradle 9.1.0, Java 25 toolchain, `--add-modules jdk.incubator.vector`, `--enable-native-access=ALL-UNNAMED`; 512-bit vectors observed in GitHub Actions CI log (`[SIMD] FloatVector.SPECIES_PREFERRED.vectorBitSize()=512`), local benchmarks run on 256-bit AVX2. |
| **Vector Distance Kernels** | `strata-core` (`VectorDistance`, `ScalarDistance`) | **Implemented / Tested** | L2², Cosine, negated Dot Product over `float[]` and `MemorySegment`-vs-`MemorySegment` (`VectorDistanceTest`: 10 tests; `ScalarDifferentialTest`: 163 tests; `DistancePropertiesTest`: 4 jqwik property tests). |
| **Search Result Ordering** | `strata-core` (`SearchResult`) | **Implemented / Tested** | Ascending distance score, tie-breaking by ascending `pointId` (`SearchResultTest`: 3 tests). |
| **Off-Heap FFM Wrapper** | `strata-core` (`OffHeapMemorySegment`) | **Implemented / Tested** | Shared `Arena` with 64-byte alignment, bulk `MemorySegment.copy`, idempotent `close()`, and allocation-failure cleanup (exercised across `VectorDistanceTest`, `ScalarDifferentialTest`, `FlatIndexTest`, `HnswIndexTest`). |
| **Exact Flat Index** | `strata-core` (`FlatIndex`) | **Implemented / Tested** | Contiguous off-heap storage, doubling growth, `add`/upsert, swap-remove `delete(long)`, bounded max-heap search (allocates `SearchResult` only on top-k heap insertions; `FlatIndexTest`: 32 tests), with no measurable slowdown on segment-vs-segment A/B benchmarks. |
| **HNSW Index** | `strata-core` (`HnswIndex`) | **Implemented / Tested** | Off-heap vectors, primitive binary heaps in `searchLayer`, deterministic invariant/oracle/tie-aware tests (`HnswIndexTest`: 12 tests). Limits: `3/50` identical duplicates reachable at `M0 = 8` (`2` returned in tie test), insert passes only closest candidate down a layer, seed/order/machine/JDK/width determinism, not thread-safe, on-heap adjacency, no `delete`, validated on SIFT1M 100k prefix only, mostly single-run `(M, efConstruction)` sweeps (`n = 3` for `M = 16, efConstruction = 200`); uniform-random gate **FAIL**, SIFT1M `100k` prefix (`FlatIndex` ref) **PASS** at `ef=32`. |
| **Recall Evaluation & Benchmarks** | `strata-core` (`RecallMetrics`, `FvecsReader`, `DistanceBenchmark`, `FlatIndexSearchBenchmark`, `RecallQpsReport`) | **Implemented / Tested** | `recallAtK` and tie-aware `recallAtKTieAware` (`RecallMetricsTest`: 11 tests); streaming `.fvecs`/`.ivecs` reader (`FvecsReaderVerifier`: 12 checks); Stage 1 results in [benchmarks/results/stage1-baseline.md](../benchmarks/results/stage1-baseline.md); Stage 2 uniform, clustered, and SIFT1M `100k` results in [benchmarks/results/stage2-hnsw.md](../benchmarks/results/stage2-hnsw.md). |
| **Filter Predicates** | `strata-core` (`Predicate`, `FilterEvaluator`) | **Partial** | `alwaysTrue()` and `containsSubstring()` (`FilterEvaluatorTest`: 2 tests). Typed JSON AST & bitset index (`TODO(stage-4)`) pending. |
| **Product Quantizer** | `strata-core` (`ProductQuantizer`) | **Contract Only / Stub** | `encode()` throws `UnsupportedOperationException` (`ProductQuantizerTest`: 1 test). Planned for Stage 3. |
| **Write-Ahead Log (WAL)** | `strata-storage` (`WriteAheadLog`, `WalRecord`, `WalRecordType`) | **Contract Only / Stub** | `WalRecord` validation tested (`WalRecordTest`: 2 tests). File persistence, CRC32 checksums, `force(true)`, and `replay()` pending. |
| **Segments, Tombstones, Manifest** | `strata-storage` (`Segment`, `TombstoneStore`, `StorageManifest`) | **Contract Only / Stub** | Interfaces and metadata record defined; runtime implementations pending. |
| **Dataset Generators** | `benchmarks/` (`datasets.py`, `generate_filtered.py`) | **Implemented** | Generates synthetic normalized vectors and structured JSONL payloads. |
