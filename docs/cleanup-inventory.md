This describes the repo before the lean-core cleanup (tag `pre-cleanup`).

# STRATA Cleanup Inventory (`cleanup/lean-core`)

- **Date:** 2026-12-06
- **Backup Tag:** `pre-cleanup` (`0ec557b03c5bc3d45d422c316f4fa34ff17eebe3`, on `phase-1-kernels-flat`)
- **Working Branch:** `cleanup/lean-core`
- **Status:** **APPROVED & EXECUTED**

---

## 1. Phase 0 Baseline (`./gradlew test` before cleanup)

- `.\gradlew.bat test --no-daemon --console=plain` **FAILED** at `:strata-engine:extractIncludeProto` (Windows/OneDrive MD5 lock error on `buf/validate/validate.proto`).
- `.\gradlew.bat :strata-core:test :strata-storage:test :strata-query:test --no-daemon --console=plain` **PASSED** (`BUILD SUCCESSFUL in 25s`).
- Baseline XML test totals: `130` tests across `5` modules (`strata-core`: 115, `strata-engine`: 8, `strata-query`: 3, `strata-storage`: 2, `strata-cli`: 2).

---

## 2. Impact Map Summary

- **`service/`, `console/`, `clients/`, `docker/`, `compose.yaml`, `.env.example`:** Zero Java callers. Removed cleanly along with `service-gateway` and `console-ui` CI jobs.
- **`strata-engine/`, `strata-cli/`, `proto/`, `buf.yaml`, `buf.gen.yaml`:** Zero callers in `strata-core` or `strata-storage`. `RequestValidator` (4 tests) and `TenantContextInterceptor` (4 tests) were verified real and tested, and remain recoverable from `pre-cleanup` when a network layer returns. Removing `strata-engine/` eliminated the `:strata-engine:extractIncludeProto` Windows build failure.
- **`strata-query/`:** Merged `Predicate`, `FilterEvaluator`, and `FilterEvaluatorTest` (excluding `Bm25Scorer`) into `strata-core` under `tech.pujit.strata.core.filter`. Removed empty planner/hybrid/BM25 stubs (`Bm25Scorer`, `HybridSearchCombiner`, `QueryPlanner`, `QueryPlan`, `ExecutionStrategy`, `QueryExecutor`, `QueryTrace`).
- **Kept-Module Stubs Removed:** `IvfPqIndex` (`strata-core`), `CompactionPolicy` (`strata-storage`), `SnapshotManager` (`strata-storage`).
- **Benchmarks & Workflows:** Kept `benchmarks/datasets.py`, `benchmarks/generate_filtered.py`, and `benchmarks/results/README.md`. Removed scaffold/HTTP-dependent benchmark scripts (`filtered_bench.py`, `compare.py`, `regression.sh`, `run_quick.sh`, `run_all.sh`). Removed `.github/workflows/bench.yml` because `strata-core` currently has no `src/jmh/` benchmark sources. Removed `.github/workflows/release.yml` and trimmed `.github/workflows/ci.yml` to the Java job.
- **Docs:** Merged `docs/design/000..005` into [DESIGN.md](DESIGN.md) (dropping Node/React references and noting `pre-cleanup` recovery for `RequestValidator` / `TenantContextInterceptor`). Removed `demo/`, `docs/architecture.md`, `docs/api.md`, `docs/benchmarks.md`, `docs/ops/`, and `docs/reports/`.

---

## 3. Final Repository Inventory

### Kept & Active Files

| path | what it does (1 line) | real logic or stub/TODO | tests exist? | depended on by | Status |
|---|---|---|---|---|---|
| `build.gradle.kts` | Root Gradle build: Java 25 toolchain, Vector API & FFM flags, test deps | Real logic | Yes | All subprojects | **KEEP** |
| `settings.gradle.kts` | Includes `strata-core` and `strata-storage` with Foojay plugin | Real logic | Yes | Root build | **KEEP** |
| `gradle.properties` | JVM heap/parallel flags, `strata.java.version=25`, `version=0.1.0` | Real config | Yes | Root build | **KEEP** |
| `gradle/libs.versions.toml` | Pinned versions for JUnit 5, jqwik, AssertJ, JMH, SLF4J, Logback | Real config | Yes | Subprojects | **KEEP** |
| `gradlew`, `gradlew.bat`, `gradle/wrapper/*` | Gradle 9.1.0 wrapper | Real tooling | Yes | Build & CI | **KEEP** |
| `STRATA_VERSION` | Canonical version string (`0.1.0`) | Real config | No | `README.md` | **KEEP** |
| `README.md` | Honest single-page overview, status, build/test instructions | Real doc | No | Repo root | **KEEP** |
| `.github/workflows/ci.yml` | GitHub Actions workflow running `./gradlew build test` on JDK 25 | Real config | CI | Repo CI | **KEEP** |
| `.gitignore`, `.editorconfig`, `.gitattributes` | Git exclusions (including `strata-*/bin/`), formatting, line endings | Real config | No | Git / IDEs | **KEEP** |
| `strata-core/build.gradle.kts` | Core module Gradle config with JMH plugin | Real config | Yes | `:strata-core` | **KEEP** |
| `strata-core/.../distance/DistanceFunction.java` | Enum of `COSINE`, `EUCLIDEAN`, `DOT_PRODUCT` | Real logic | Yes | Kernels, `FlatIndex` | **KEEP** |
| `strata-core/.../distance/ScalarDistance.java` | Scalar float reference distance kernels | Real logic | Yes (82) | Differential tests | **KEEP** |
| `strata-core/.../distance/VectorDistance.java` | SIMD `FloatVector` kernels with scalar tail fallback | Real logic | Yes (93) | `FlatIndex`, tests | **KEEP** |
| `strata-core/.../memory/OffHeapMemorySegment.java` | Java FFM `Arena.ofShared()` off-heap float buffer wrapper | Real logic | Yes (1) | Tests | **KEEP** |
| `strata-core/.../index/SearchResult.java` | Immutable `(pointId, score)` sorted ascending by score then ID | Real logic | Yes (3) | `VectorIndex`, `FlatIndex` | **KEEP** |
| `strata-core/.../index/VectorIndex.java` | Common index interface (`size`, `dimension`, `add`, `search`, `close`) | Real contract | Yes | `FlatIndex`, `HnswIndex` | **KEEP** |
| `strata-core/.../index/flat/FlatIndex.java` | Exact brute-force vector index (`TODO(phase-1b)` off-heap storage) | Real logic | Yes (19) | Oracle tests | **KEEP** |
| `strata-core/.../index/hnsw/HnswIndex.java` | HNSW graph index scaffold (`TODO(phase-2)`) | Stub (implement next) | No | Planned | **KEEP** |
| `strata-core/.../quantize/ProductQuantizer.java` | Product quantizer scaffold (`TODO(phase-3)`) | Stub (implement next) | No | Planned | **KEEP** |
| `strata-core/.../filter/Predicate.java` | Functional predicate interface on JSON payload (merged from `strata-query`) | Real contract | Yes (2) | `FilterEvaluator` | **MERGED** |
| `strata-core/.../filter/FilterEvaluator.java` | `alwaysTrue()` and `containsSubstring()` payload filters (`TODO(phase-4)`) | Minimal real logic | Yes (2) | `FilterEvaluatorTest` | **MERGED** |
| `strata-core/src/test/...` (6 test classes) | 117 JUnit 5 + jqwik tests (`115` core + `2` filter) | Real tests | 117 pass | `strata-core:test` | **KEEP** |
| `strata-storage/build.gradle.kts` | Storage module Gradle config depending on `:strata-core` | Real config | Yes | `:strata-storage` | **KEEP** |
| `strata-storage/.../wal/WalRecordType.java` | Enum (`UPSERT`, `DELETE`, `CHECKPOINT`) | Contract (implement next) | Yes (2) | `WalRecord` | **KEEP** |
| `strata-storage/.../wal/WalRecord.java` | Immutable WAL record validating non-negative LSN and non-null type | Contract + check | Yes (2) | `WriteAheadLog` | **KEEP** |
| `strata-storage/.../wal/WriteAheadLog.java` | WAL contract (`append`, `flush`, `flushedLsn`, `replay`, `close`) | Contract (implement next) | No | Planned | **KEEP** |
| `strata-storage/.../segment/Segment.java` | Immutable sealed segment contract | Contract (implement next) | No | Planned | **KEEP** |
| `strata-storage/.../segment/TombstoneStore.java` | Versioned epoch tombstone contract | Contract (implement next) | No | Planned | **KEEP** |
| `strata-storage/.../manifest/StorageManifest.java` | Durable collection metadata & checkpoint LSN record | Contract (implement next) | No | Planned | **KEEP** |
| `strata-storage/src/test/.../wal/WalRecordTest.java` | Tests valid `WalRecord` creation and negative-LSN rejection | Real tests | 2 pass | `strata-storage:test` | **KEEP** |
| `benchmarks/datasets.py` | Unit-sphere synthetic float32 vector generator (NumPy) | Real logic | `py_compile` | `generate_filtered.py` | **KEEP** |
| `benchmarks/generate_filtered.py` | JSONL synthetic vector + metadata corpus generator | Real logic | `py_compile` | Benchmarks | **KEEP** |
| `benchmarks/results/README.md` | Policy forbidding fabricated benchmark numbers | Real doc | No | `benchmarks/` | **KEEP** |
| `docs/DESIGN.md` | Consolidated architecture, storage, HNSW, filter cost model & concurrency spec | Real doc | No | Docs | **MERGED** |
| `docs/implementation-status.md` | Honest subsystem status matrix | Real doc | No | `README.md` | **KEEP** |
| `docs/cleanup-inventory.md` | Restoration index for removed scaffolds and modules | Real doc | No | Docs | **KEEP** |

### Removed Items (Recoverable from Git Tag `pre-cleanup`)

| Removed Item(s) | Commit Group | Reason |
|---|---|---|
| `service/`, `console/`, `clients/`, `docker/`, `compose.yaml`, `.env.example` | Group 1 | Scaffolds/stubs with no working persistence or backend engine behind them |
| `strata-cli/`, `strata-engine/`, `proto/`, `buf.yaml`, `buf.gen.yaml`, `.github/workflows/release.yml` | Group 2 | Unwired gRPC server (`Main.java` had 0 bound services), CLI stub, and Windows proto build blocker |
| `strata-query/` (except merged filter files: `Bm25Scorer`, `HybridSearchCombiner`, `QueryPlanner`, `QueryPlan`, `ExecutionStrategy`, `QueryExecutor`, `QueryTrace`) | Group 3 | Interfaces/stubs without implementations; working filter predicates moved to `strata-core` |
| `IvfPqIndex.java`, `CompactionPolicy.java`, `SnapshotManager.java` | Group 4 | Deferred/unneeded stubs (`IvfPqIndex` dropped in favor of HNSW + PQ) |
| `benchmarks/filtered_bench.py`, `compare.py`, `regression.sh`, `run_quick.sh`, `run_all.sh`, `.github/workflows/bench.yml`, `demo/`, `docs/architecture.md`, `api.md`, `benchmarks.md`, `ops/`, `reports/`, `docs/design/` | Group 5 | Scaffold benchmark scripts targeting cut `:8080`, `bench.yml` with no `src/jmh/`, redundant/stale docs |
