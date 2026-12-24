# STRATA Stage 4a Write-Ahead Log Measurements & Crash Gate (`WP4`)

## Environment & Measurement Conditions

- **Date:** `2026-12-24`
- **Commit Benchmarked:** `fe65fac` (`stage-4a/wal`) + `WalReport.java` (`88 / 100` strict lines)
- **Build Command:**
  `.\gradlew.bat :strata-core:jar :strata-storage:jar :strata-storage:testClasses --no-daemon --console=plain`
- **Benchmark Command (`3` separate JVMs in `%TEMP%\strata-wp4b` outside OneDrive, deleted afterward):**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe -Djava.io.tmpdir=%TEMP%\strata-wp4b\tmp --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp "%TEMP%\strata-wp4b\classes;%TEMP%\strata-wp4b\strata-storage-0.1.0.jar;%TEMP%\strata-wp4b\strata-core-0.1.0.jar" tech.pujit.strata.storage.wal.WalReport 500 100000`
- **CPU:** `Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz`
- **OS:** `Microsoft Windows 11 Pro 10.0.26300`
- **JDK:** Eclipse Temurin OpenJDK `25.0.4.1+1-LTS` (`-Xmx1g`, `maxHeapMiB = 1024`, `FloatVector.SPECIES_PREFERRED` = `256` bits AVX2)
- **Disk (`Get-PhysicalDisk`):** `ESSENCORE SATA SSD` (`MediaType = SSD`, `BusType = SATA`, `512,110,190,592 B`)
- **System State:** Plugged in (AC power), Windows "Best performance" mode, heavy apps closed, OneDrive sync paused, hands off during execution.
- **Single-Laptop Scope & Variance Limitation:** All timings and throughputs below are from **this one laptop and SATA SSD** (`i5-8250U` / `ESSENCORE SATA SSD`). `FileChannel.force(true)` and OS page-cache flush behavior vary substantially by disk firmware, controller cache, and thermal state (`syncOnAppend = false` with end-of-batch `sync()` spanned `48,167–137,543 ops/s`), so do not quote speedup ratios; batched mode is roughly two orders of magnitude faster than per-record `force(true)` and is not durable per record.

## Durability Claims (What Was Tested vs. Not Tested)

- **Tested (`266` total repo tests: `251` `strata-core`, `15` `strata-storage`):** `WalCrashTest` (`4`), `WalWriterReaderTest` (`5`), `WalRecoveryDurableIndexTest` (`4`), and `WalRecordTest` (`2`) verify every-byte truncation (`0..fullLength`) at `dim = 8` (`54` ops) and `dim = 128` (`6` ops) (`WalCrashTest` ran in `54.6 s` on an idle machine at `fe65fac` and `93.2 s` when run concurrently with `:strata-core:test`, so the `"about 60 s"` threshold holds only on an idle machine), `XOR 0x01` (lowest-bit) flips of every byte of the last record, `10` sampled `XOR 0x01` earlier-record flips, `FlatIndex` equivalence across `3` metrics × `3` fixed seeds, and child-JVM kills via `Process.destroyForcibly()`.
- **Not Tested & Explicit Limits:** The child-JVM kill test (`C4`) does **not** exercise `FileChannel.force(true)` because OS-cached `write()` calls already survive process termination. Neither OS kernel crash, physical power loss, whether the SSD honored the flush, multi-record or zero-filled tails after an OS crash with `syncOnAppend = false`, nor multi-threaded concurrency were tested. Known limits: single writer (`tryLock()`), not thread-safe, `FlatIndex` only (HNSW/PQ are non-durable), whole-log startup replay, last-record bit flips drop silently as torn tail, forward-probe false positive (`MAX_FRAME_BYTES` bounded cost), logged mutations commit even if `FlatIndex` apply throws (fail-stop + replay), Windows read-block while lock is held, and sampled (not exhaustive) C2 earlier-record flips.

---

## Stage 4a Exit Gate (`WalCrashTest`, Run Inside System Temp)

Exit criteria C1–C6 are verified cleanly in [WalCrashTest.java](../../strata-storage/src/test/java/tech/pujit/strata/storage/wal/WalCrashTest.java) (`54.6 s` idle at `fe65fac` / `93.2 s` concurrent with core tests; `"~60 s"` threshold holds only on an idle machine):

| Criterion | Verified Scope | Observed Time (Idle `fe65fac` / Concurrent XML) | Verdict |
|---|---|---:|---|
| **C1 Truncation** | Every byte offset `0..fullLength` (`0` skipped) for `dim = 8` (`54` mixed ops) & `dim = 128` (`6` mixed ops), `syncOnAppend = false`, post-recovery append & second recovery | `51.262s` / `88.371s` | **PASS** |
| **C2 Corruption** | `XOR 0x01` (lowest bit) flip of every byte of the last record -> torn-tail drop; `10` sampled `XOR 0x01` earlier-record flips -> loud `IOException` | `1.444s` / `1.617s` | **PASS** |
| **C3 Equivalence** | `3` metrics (`EUCLIDEAN`, `COSINE`, `DOT_PRODUCT`) × `3` seeds (`7`, `42`, `31415`), `200` mixed ops w/ mid-run reopens vs direct `FlatIndex` | `0.913s` / `0.577s` | **PASS** |
| **C4 / C5 / C6 Kill & Lock** | Child JVM `--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED` killed via `Process.destroyForcibly()` at `{5, 18, 35}` ACKs (logged prefix + at most `1` extra record, `maxPrinted .. maxPrinted+1`), gapless LSN continuation (C5), cross-JVM `tryLock()` conflict & release retry (C6) | `0.953s` / `2.643s` | **PASS** |

*Durability honesty note:* `C4` process kills exercise OS page-cache persistence of `write()`; they do **not** simulate OS kernel crash or hardware power-loss survival across `FileChannel.force(true)`.

---

## Throughput, Replay & Log Size Measurements (`dim = 128`, `n = 3` Separate JVMs)

Each JVM runs a `1,000`-record warmup + replay, then measures:
1. **`syncOnAppend = true`:** `500` consecutive `UPSERT` appends (`dim = 128`) calling `FileChannel.force(true)` on every record.
2. **`syncOnAppend = false`:** `100,000` consecutive `UPSERT` appends (`dim = 128`) calling `sync()` (`FileChannel.force(true)`) once after all `100,000` records.
3. **Replay (`100k`):** `WalRecovery.recover(...)` reading and replaying all `100,000` `UPSERT` records (`54,100,008 B` WAL) into a fresh off-heap `FlatIndex` (`dim = 128`, `EUCLIDEAN`).
4. **Log bytes per record:** Exact on-disk WAL bytes minus the `8 B` header (`"STRA"` + version `1`), measured across `UPSERT` (`500` & `100,000` records) and `DELETE` (`100` records).

### Summary Statistics (`n = 3` Separate JVMs, Single Laptop / `ESSENCORE SATA SSD`)

| Metric (`dim = 128`) | Mean ± Sample SD | Observed Range (`min..max`) |
|---|---|---|
| **`syncOnAppend = true` (`500` ops)** | **`290.65 ± 4.15 ops/s`** (`1,720.50 ± 24.52 ms`, ~`3.44 ms/op`) | `286.70–294.98 ops/s` (`1,695.06–1,743.99 ms`) |
| **`syncOnAppend = false` (`100k` + final `sync`)** | **`105,729.60 ± 49,942.89 ops/s`** (`1,187.91 ± 769.39 ms`) | `48,166.90–137,543.12 ops/s` (`727.04–2,076.11 ms`) |
| **Replay `100k` records (`WalRecovery` -> `FlatIndex`)** | **`92,855.32 ± 4,950.71 rec/s`** (`1,079.05 ± 59.35 ms`) | `87,141.47–95,865.35 rec/s` (`1,043.13–1,147.56 ms`) |
| **Bytes per `UPSERT` (`dim = 128`)** | **`541.00 B`** (`512 B` floats + `17 B` framing [`length`, `LSN`, `type`, `CRC32`] + `12 B` record fields [`8 B` `pointId`, `4 B` `dim`]; `3.32%` framing-only and `5.66%` framing+fields of the `512 B` vector payload; `3.14%` and `5.36%` of the `541 B` record) | Exact (`270,508 B` / `500`; `54,100,008 B` / `100k`) |
| **Bytes per `DELETE`** | **`25.00 B`** (`8 B` pointId + `17 B` length/LSN/type/CRC) | Exact (`2,508 B` / `100` deletes) |

### Individual JVM Runs (`-Xmx1g`, Outside OneDrive in `%TEMP%`)

| JVM Run | `syncOnAppend=true` (`500` ops) | `syncOnAppend=false` (`100k` ops) | Replay `100k` (`WalRecovery`) | Wall Time (s) |
|---:|---|---|---|---:|
| **1** | `1,722.45 ms` (`290.28 ops/s`) | `727.04 ms` (`137,543.12 ops/s`) | `1,147.56 ms` (`87,141.47 rec/s`) | `3.90` |
| **2** | `1,743.99 ms` (`286.70 ops/s`) | `760.58 ms` (`131,478.78 ops/s`) | `1,043.13 ms` (`95,865.35 rec/s`) | `3.86` |
| **3** | `1,695.06 ms` (`294.98 ops/s`) | `2,076.11 ms` (`48,166.90 ops/s`) | `1,046.47 ms` (`95,559.15 rec/s`) | `5.15` |

---

## Plain-Words Reading

1. **Per-record `force(true)` cost (~`290` ops/s, ~`3.4 ms`/append):** Flushing the SATA SSD write cache on every mutation limits single-writer `UPSERT` throughput to `286.70–294.98 ops/s` (`290.65 ± 4.15 ops/s`) on this laptop. Batching `100,000` writes with `syncOnAppend = false` into the OS page cache plus one final `sync()` runs at `48k–137k ops/s` (`48,167–137,543 ops/s`, roughly two orders of magnitude faster, not durable per record).
2. **Run 3 variance on `syncOnAppend = false`:** Run 3 took `2,076 ms` vs `727–761 ms` in Runs 1–2 when committing `54.1 MB` in the single final `sync()` call (cause not investigated).
3. **Warm-cache `100k`-record replay (~`93k` rec/s, `1.04–1.15s`):** Because `WalReport.measureUnsyncedAndReplay` writes `batch.wal` immediately before calling `WalRecovery.recover(...)` in the same JVM, the `54.10 MB` WAL file was **warm in the OS page cache** during replay (cold-disk replay was not measured). Even with unbuffered `readBytesAt` record reads (`200,000` `FileChannel.read` calls) plus CRC32 verification and `FlatIndex` insertion, warm replay completes in ~`1.1s`.
4. **Exact log bytes per record (`541 B` upsert, `25 B` delete):** Each `128d` `UPSERT` adds `17 B` framing (`length`, `LSN`, `type`, `CRC32`) plus `12 B` record fields (`8 B` `pointId`, `4 B` `dim`) over the `512 B` vector payload (`3.32%` framing-only and `5.66%` framing+fields of the `512 B` payload; `3.14%` and `5.36%` of the `541 B` record), yielding `54,100,008 B` for `100,000` inserts.
