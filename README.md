# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

A from-scratch, single-node, filter-aware vector database core in Java 25 using `jdk.incubator.vector` and the Foreign Function & Memory (FFM) API. CI runs on 512-bit vectors (`[SIMD] FloatVector.SPECIES_PREFERRED.vectorBitSize()=512`); local runs and all benchmarks use 256-bit (AVX2) on one laptop (`i5-8250U`, `ESSENCORE SATA SSD`, `-Xmx1g`).

- **Stage 2 HNSW (`M=16, efConstruction=200, dim=128, EUCLIDEAN`, `256`-bit laptop):** Uniform random `100k` **FAIL** (best `0.67` recall at `ef=256`, `~4x`). SIFT1M `100k` prefix (`1,000` queries, `FlatIndex` ref, `-Xmx1g`) **PASS** at `ef=32` (`0.9528` narrow; `0.988` at `ef=64`; ~`20x–60x` noisy). Clustered `100`-cluster diagnostic reached `~0.99` at `~35x` (`ef=64`). Full `1M` not run ([stage2-hnsw.md](benchmarks/results/stage2-hnsw.md)).
- **Stage 3 PQ (`subvectors=16, 8-bit, keepOriginals=true, R=100, dim=128, EUCLIDEAN`, `SIFT1M 100k` prefix, `1,000` queries, `FlatIndex` ref, trained on `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, 3 JVMs):** Code-store compression **PASS** `32.00x` (`1.6 MB` codes vs `51.2 MB` raw; `keepOriginals=true` also retains `51.2 MB` raw off-heap, so total memory is not reduced); tie-aware `Recall@10` **PASS** `0.9909`; speedup **PASS** roughly `1.5x–2.5x` (`1.61x–2.43x`, Flat varied `81–176` QPS). Codes-only (`R=0`) saves memory, but recall drops to `0.63` (`M=16`) / `0.77` (`M=32`) and `M=32` is `0.86x` vs Flat ([stage3-pq.md](benchmarks/results/stage3-pq.md)).
- **Stage 4a WAL (`WalWriter`, `WalReader`, `WalRecovery`, `DurableFlatIndex`, `dim=128`, `3` JVMs, outside OneDrive):** Per-append `force(true)` ~`290` ops/s (~`3.4 ms`/op); batched `syncOnAppend=false` `48k–137k` ops/s (OS-cache writes + one final flush—roughly two orders of magnitude faster, not durable per record); warm-cache `100k` replay ~`93k` rec/s; exact `UPSERT` `541 B` (`512 B` vector + `17 B` framing + `12 B` fields = `3.32%` / `5.66%` of vector payload), `DELETE` `25 B`. Crash gate C1–C6 passes in `WalCrashTest` (`54.6 s` idle; `93.2 s` concurrent with core tests, so `"~60 s"` holds on an idle machine only) ([stage4a-wal.md](benchmarks/results/stage4a-wal.md)).

## Durability Claims & Known Limitations

- **Tested vs. Not Tested:** Crash tests prove recovery across every-byte truncation (`dim=8` `54` ops, `dim=128` `6` ops), `XOR 0x01` (lowest-bit) flips of every byte of the last record, `10` sampled `XOR 0x01` earlier-record flips, seeded `FlatIndex` equivalence (`3 x 3`), and child-JVM kill (`Process.destroyForcibly`). Child kills do **not** exercise `force(true)` (OS cache already survives process kill). OS kernel crash, physical power loss, hardware flush compliance, multi-record/zero-filled un-synced OS-crash tails, and concurrency were **not** tested; no power-loss survival or general speed claim is made.
- **Stage 4a Limits:** Single writer (`tryLock()`), not thread-safe, `FlatIndex` only (HNSW/PQ are non-durable), whole-log startup replay, last-record bit flips drop silently, forward-probe false positive (fails loudly) with `MAX_FRAME_BYTES` bound, logged mutations commit even if apply throws (fail-stop + replay), Windows read-block under writer lock, sampled (not exhaustive) C2 earlier flips. Stage 4b contracts (`Segment`, `TombstoneStore`, `StorageManifest`, typed filters) remain **Planned**.

## Modules & Build (`266` Tests: `251` Core, `15` Storage)

- `strata-core/` — `VectorDistance`/`ScalarDistance` (`177`), `FlatIndex` (`32`), `SearchResult` (`3`), `HnswIndex` (`12`), `ProductQuantizer`/`PqFlatIndex` (`14`), `RecallMetrics` (`11`), `FilterEvaluator` (`2`), JMH/report harnesses.
- `strata-storage/` — Stage 4a binary WAL/recovery/`DurableFlatIndex` (`WalWriterReaderTest` `5`, `WalRecoveryDurableIndexTest` `4`, `WalCrashTest` `4`, `WalReport` harness) + pre-4a `WalRecordTest` (`2`).
- Details: [docs/DESIGN.md](docs/DESIGN.md) and [docs/implementation-status.md](docs/implementation-status.md).

```bash
./gradlew build test
```
