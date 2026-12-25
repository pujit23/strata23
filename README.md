# STRATA v0.1.0

[![CI](https://github.com/pujit23/strata23/actions/workflows/ci.yml/badge.svg)](https://github.com/pujit23/strata23/actions/workflows/ci.yml)
[![Version](https://img.shields.io/badge/version-0.1.0-blue.svg)](STRATA_VERSION)
[![Java](https://img.shields.io/badge/Java-25%20(Vector%20API)-orange.svg)](https://openjdk.org/)

Single-node, filter-aware vector database core in Java 25 (`jdk.incubator.vector`, FFM `MemorySegment`/`Arena`). CI runs on 512-bit vectors (`[SIMD] FloatVector.SPECIES_PREFERRED.vectorBitSize()=512`); local runs and all benchmarks use 256-bit (AVX2) on one laptop (`i5-8250U`, `ESSENCORE SATA SSD`, `-Xmx1g`).

- **Stage 2 HNSW (`M=16, efConstruction=200, dim=128, EUCLIDEAN`, `256`-bit laptop):** Uniform random `100k` **FAIL** (best `0.67` at `ef=256`, `~4x`). SIFT1M `100k` prefix (`1,000` queries, `FlatIndex` ref, `-Xmx1g`) **PASS** at `ef=32` (`0.9528` narrow; `0.988` at `ef=64`; ~`20x–60x` noisy). Clustered `100`-cluster diagnostic reached `~0.99` at `~35x`. Full `1M` not run ([stage2-hnsw.md](benchmarks/results/stage2-hnsw.md)).
- **Stage 3 PQ (`M=16, 8-bit, keepOriginals=true, R=100, dim=128, EUCLIDEAN`, `SIFT1M 100k` prefix, `1,000` queries, `FlatIndex` ref, `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, `3` JVMs):** Code-store compression **PASS** `32.00x` (`keepOriginals=true` also retains `51.2 MB` raw floats, so total RAM is not reduced); tie-aware `Recall@10` **PASS** `0.9909`; speedup **PASS** roughly `1.5x–2.5x` (`1.61x–2.43x`; Flat `81–176` QPS). Codes-only (`R=0`) drops recall to `0.63` (`M=16`) / `0.77` (`M=32`) ([stage3-pq.md](benchmarks/results/stage3-pq.md)).
- **Stage 4a WAL (`DurableFlatIndex`, `dim=128`, `3` JVMs, outside OneDrive):** Per-append `force(true)` ~`290` ops/s (`~3.4 ms`); batched `syncOnAppend=false` `48k–137k` ops/s (OS cache + 1 flush, not durable per op); warm `100k` replay ~`93k` rec/s; `UPSERT` `541 B` / `DELETE` `25 B`. `WalCrashTest` (`54.6 s` idle / `93.2 s` concurrent) passes C1–C6 ([stage4a-wal.md](benchmarks/results/stage4a-wal.md)).
- **Stage 4b Segmented Durability (`SegmentedDurableIndex`, `dim=128`, `EUCLIDEAN`, `100k`, `256`-bit laptop, `-Xmx1g`, `3` JVMs, warm OS page cache, cold disk not measured):** Checkpointed `open()` (`90k` sealed + `10k` WAL, ~`0.13–0.16 s`) vs whole-log `open()` (`100k` WAL, ~`1.4–1.8 s`) ran **roughly an order of magnitude** faster (`25–31 ms` standalone `CRC32` over `52.00 MB`); `100k` `seal()` `0.5–2.0 s` (cause of variance not investigated; `52,000,176 B` on disk). Retained Java heap is ~`102 B/live ID` at `100k` (`1M` ~`97 MiB` is an extrapolation). Search over `1..64` clean segments takes ~`8–12 ms/query` with no measurable difference **when all entries are live** (dead-entry scan cost was **not** measured; do not claim segment count is free in general). Crash gate S1–S7 passes in `SegmentCrashTest` + `SegmentedDurableIndexTest` (`0` skips on Windows) ([stage4b-segments.md](benchmarks/results/stage4b-segments.md)).

- **Stage 5 Live Demo (`strata-demo`, `http://127.0.0.1:8080/`):** Loopback JDK `HttpServer` + offline-bundled vanilla UI (`Fraunces` & `IBM Plex Sans` `.woff2` + `OFL.txt` in-repo, zero external requests) serving 5 views: `Search & 2D Map` (default Query `1` showing PQ `Missed`/`Extra`, FLIP transitions, `Show all` zoom, Present mode `P`), `Benchmarks`, `Memory & PQ` (startup `100`-query live recall vs `1,000`-query Stage 3 sweep), `Durability Lab` (`autoSealOps=4` child kill + `SIMULATED` torn tail), and `Architecture` stack. **Measured `100k` startup time: about `4 minutes`** (`201–253 s`, dominated by PQ `k`-means++); pass `--quick` for `20k` rehearsal. **Not built:** typed metadata filters, query planner, segment compaction, concurrent readers/epochs, durable HNSW/PQ, IVF, PQ `COSINE`.

## Durability Claims & Known Limitations

- **Tested vs. Not Tested:** Automated suites prove recovery across S1–S7 (`SegmentedDurableIndex`) and C1–C6 (`DurableFlatIndex`): exact post-checkpoint replay counts (`10` / `0`), full `S0`–`After S8` commit-point states, every-byte temp/WAL truncations (including `0..15 B` unlisted orphan `v2` WALs), attached-WAL lock release on Windows orphan-delete failure (`open()` failure cleanup), single-bit flips, multi-metric/seed `FlatIndex` parity, fast-path/bitset TRAP scans, and child-JVM `Process.destroyForcibly()` kills (S6 kill points are ack-count based, not targeting the seal window; S2 covers every seal step). **Not tested:** OS kernel crash, physical power loss, hardware drive flush behavior, cold-disk latency, multi-record un-synced OS-crash tails, and Linux `fsyncDir`/CI on Stage 4b until pushed. No power-loss survival or general speed claim is made.
- **Known Limitations:** Single writer (`tryLock()`), not thread-safe (`Section 5` Planned); only `FlatIndex` is durable (`HnswIndex` and `PqFlatIndex` are insert-only and non-durable); no compaction (`space amplification`); $O(N)$ `liveSegMap` Java heap; per-segment `CRC32` verify at `open()`; synchronous blocking `seal()`; no Windows directory `fsync`; missing/corrupt `MANIFEST` fails loudly; **typed metadata filters and the cost-based query planner are not built**.

## Modules & Build (`303` Tests: `252` Core, `32` Storage, `19` Demo)

- `strata-core/` — `VectorDistance`/`ScalarDistance` (`177`), `FlatIndex` (`33`), `HnswIndex` (`12`), `PqFlatIndex`/`ProductQuantizer` (`14`), `RecallMetrics` (`11`), `SearchResult` (`3`), `FilterEvaluator` (`2`).
- `strata-storage/` — `SegmentedDurableIndexTest` (`9`), `SealedSegmentManifestTest` (`5`), `SegmentCrashTest` (`4`), `WalRecoveryDurableIndexTest` (`5`), `WalWriterReaderTest` (`5`), `WalCrashTest` (`4`), `WalReport`, `SegmentReport`.
- `strata-demo/` — `DemoCoreServerTest` + `DemoDurabilityPcaTest` (`19`): `DemoHttpServer`, `DemoEngine`, `DurabilityLabService`, `DemoLabChildMain`, `PcaProjector`, `static/` UI. See [docs/DESIGN.md](docs/DESIGN.md) & [docs/implementation-status.md](docs/implementation-status.md).

```bash
./gradlew build test :strata-demo:installDist
# Run live demo on Windows with Java 25 (about 4 min startup at 100k; add --quick for 20k):
$env:JAVA_HOME = 'C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2'
.\strata-demo\build\install\strata-demo\bin\strata-demo.bat --data C:\data\sift\sift --port 8080
```
