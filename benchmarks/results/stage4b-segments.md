# STRATA Stage 4b Segmented Durable Index Measurements & Crash Gate (`WP4`)

## Environment & Measurement Conditions

- **Date:** `2026-12-24`
- **Commit Benchmarked:** `b346760` (`stage-4b/segments`) + [SegmentReport.java](../../strata-storage/src/test/java/tech/pujit/strata/storage/segment/SegmentReport.java) (`99 / 100` strict non-blank, non-comment, non-import lines; `Files.deleteIfExists` cleanup hardened in `WP4d`, `0` benchmark logic changes)
- **Build Command:**
  `.\gradlew.bat :strata-core:jar :strata-storage:jar :strata-storage:testClasses --no-daemon --console=plain`
- **Benchmark Command (`3` separate JVMs in `%TEMP%\strata-seg-wp4b` outside OneDrive, deleted afterward):**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe -Djava.io.tmpdir=%TEMP%\strata-seg-wp4b\tmp --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp "%TEMP%\strata-seg-wp4b\classes;%TEMP%\strata-seg-wp4b\strata-storage-0.1.0.jar;%TEMP%\strata-seg-wp4b\strata-core-0.1.0.jar" tech.pujit.strata.storage.segment.SegmentReport`
- **CPU:** `Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz`
- **OS:** `Microsoft Windows 11 Pro` (`10.0.26300`)
- **JDK:** Eclipse Temurin OpenJDK `25.0.4.1+1-LTS` (`-Xmx1g`, `maxHeapMiB = 1024`, `FloatVector.SPECIES_PREFERRED` = `256` bits AVX2)
- **Disk (`Get-PhysicalDisk`):** `ESSENCORE SATA SSD` (`MediaType = SSD`, `BusType = SATA`, `512,110,190,592 B`)
- **System State:** Plugged in (AC power), Windows "Best performance" mode, heavy apps closed, OneDrive sync paused, hands off during execution.
- **OS Cache & Single-Laptop Scope Limitation:** All open, CRC-verify, seal, and search measurements below are from **this one laptop and SATA SSD** (`i5-8250U` / `ESSENCORE SATA SSD`) and ran on **files warm in the OS page cache** (written moments earlier in the same JVM; cold-disk latency was not measured). Run-to-run SSD flush and thermal/CPU variance on a thin laptop is large (`seal()` spanned `0.5–2.0 s` [`503–1,990 ms`], cause of variance not investigated, and search spanned `8.25–11.63 ms/query`), so do not quote tight ratios. These measurements are ungated.

---

## Stage 4b Crash Gate (`SegmentCrashTest` + S1 Replay Count)

Verified through `WP4d` (`284` total repo tests passing on Windows with `0` skips: `252` `strata-core`, `32` `strata-storage`; `[SEG-CRASH-TIME]` total `23.400 s` at `b346760` < `60 s` target):

| Criterion | Verified Scope | Observed Time | Verdict |
|---|---|---:|---|
| **S1 / S2 (`testS1S2CommitPointTableAndEveryByteTempTruncations`, `SegmentedDurableIndexTest#checkpointedReopenReportsExactReplayedRecordCount`)** | Full Seal Commit-Point Table (`S0`–`S8`), `openedReplayedRecords()` asserting `10` replayed after `90`-op seal + `10` ops and `0` replayed immediately after `seal()`, Condition-2 lingering `W1` skip + `W2` `0..15 B` prefix truncations, every-byte truncation of `seg-000002.seg.tmp` & `MANIFEST.tmp`, parity vs `FlatIndex` (`WalRecoveryDurableIndexTest` also asserts `res.recordsReplayed() == 2` at `WalRecovery` level) | `8.568s` (`SegmentCrashTest`) | **PASS** |
| **S3 (`testS3BitFlipsMissingSegmentAndOrphans`, `SegmentedDurableIndexTest#unlistedOrphanV2WalTruncatedEveryByteCleansUpAndRecovers`, `#openFailureAfterWalAttachReleasesAttachedWalAndLock`)** | Every-byte `XOR 0x01` flips of committed `.seg` and `MANIFEST` (`IOException`), missing listed `.seg` (`IOException`), unlisted `.seg` cleanup, leftover `.tmp` cleanup, unlisted `0..15 B` torn `v2` orphan WAL cleanup + post-add reopen, and post-attach unlink-failure releasing `WalWriter`/`FileLock` (platform-probed via `Assumptions`) | `4.208s` (`SegmentCrashTest`) | **PASS** |
| **S4 / S5 (`testS4ParityAndS5ShadowingTrap`)** | `3` metrics (`EUCLIDEAN`, `COSINE`, `DOT_PRODUCT`) × `3` fixed seeds (`19`, `404`, `8080`) with interleaved ops, seals & reopens vs `FlatIndex`; shadowing TRAP (`topK = 5`, top `20` entries of `seg-1` shadowed/deleted) with both `deadSlots` bitset and `segLiveCount == entryCount` fast path | `3.862s` | **PASS** |
| **S6 (`testS6ChildKillAndS7CrossJvmLock`)** | Child JVM (`SegmentCrashChildMain`, `--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED`, `autoSealOps = 12`) killed via `Process.destroyForcibly()` at `{7, 12, 24, 36, 55}` ACKs (ack-count based kill points; seal window itself covered by `S2`), lock retry & `maxAck`/`maxAck+1` search parity (`topK = 20`), plus cross-JVM `tryLock()` conflict & post-kill lock re-acquire | `6.762s` | **PASS** |

---

## Measurements (`dim = 128`, `DistanceFunction.EUCLIDEAN`, `N = 100,000`, `n = 3` Separate JVMs)

### Summary Statistics (`mean ± sample SD`, `min..max`)

| Metric (`100,000` vectors, `dim = 128`, warm OS page cache) | Mean ± Sample SD (`n = 3`) | Observed Range (`min..max`) |
|---|---|---|
| **Whole-log `open()` (no seal, `100k` WAL replay)** | **`1,603.52 ± 201.68 ms`** | `1,418.62–1,818.59 ms` |
| **Checkpointed `open()` (`90k` sealed `1` seg + `10k` active WAL)** | **`144.75 ± 12.51 ms`** | `130.96–155.36 ms` |
| **Standalone `SealedSegment.openAndVerify` (`CRC32` over `52.00 MB`)** | **`28.10 ± 2.74 ms`** | `25.41–30.89 ms` |
| **`seal()` time (`100k` vectors -> `1` segment + `MANIFEST` + rotate)** | **`1,077.20 ± 798.99 ms`** | `502.87–1,989.66 ms` |
| **Retained Java heap after `open()` (`100k` sealed, `0` active, GC'd)** | **`10,176,776 ± 58 B`** (`~9.71 MiB`, `101.77 B/ID`) | `10,176,712–10,176,824 B` |
| **Disk bytes after `100k` seal (`0` tombstones)** | **`52,000,068 B` `.seg` + `92 B` `MANIFEST` + `16 B` `wal-000002.log`** | Exact (`52,000,176 B` total) |
| **Search latency, `1` clean segment (`1,000` warmed queries, `topK = 10`)** | **`8.964 ± 0.828 ms/query`** | `8.435–9.919 ms/query` |
| **Search latency, `4` clean segments (`1,000` warmed queries, `topK = 10`)** | **`9.392 ± 1.846 ms/query`** | `8.252–11.522 ms/query` |
| **Search latency, `16` clean segments (`1,000` warmed queries, `topK = 10`)** | **`9.550 ± 1.804 ms/query`** | `8.456–11.632 ms/query` |
| **Search latency, `64` clean segments (`1,000` warmed queries, `topK = 10`)** | **`9.341 ± 0.935 ms/query`** | `8.263–9.922 ms/query` |

### Individual JVM Runs (`-Xmx1g`, Outside OneDrive in `%TEMP%`)

| Metric | Run 1 | Run 2 | Run 3 |
|---|---:|---:|---:|
| Whole-log `100k` `open()` (`ms`) | `1,818.59` | `1,418.62` | `1,573.35` |
| `90k` sealed + `10k` WAL `open()` (`ms`) | `130.96` | `155.36` | `147.94` |
| Standalone `CRC32` segment verify (`ms`) | `30.89` | `27.99` | `25.41` |
| `100k` `seal()` (`ms`) | `739.08` | `1,989.66` | `502.87` |
| Retained Java heap at `100k` (`B`) | `10,176,712` | `10,176,792` | `10,176,824` |
| Search mean latency, `1` segment (`ms/query`) | `9.9186` | `8.4347` | `8.5392` |
| Search mean latency, `4` segments (`ms/query`) | `8.2515` | `11.5216` | `8.4015` |
| Search mean latency, `16` segments (`ms/query`) | `8.4559` | `11.6319` | `8.5615` |
| Search mean latency, `64` segments (`ms/query`) | `8.2626` | `9.8379` | `9.9216` |
| Total JVM wall time (`s`) | `56.24` | `63.45` | `53.42` |

*(Every search run returned identical checksum `sink = 55332946` across `1, 4, 16, 64` segments.)*

---

## Plain-Words Reading

1. **Checkpointed `open()` (`~0.13–0.16 s`) vs. whole-log `open()` (`~1.4–1.8 s`) while warm in OS page cache:** Opening `90k` sealed vectors plus `10k` unsealed WAL records ran **roughly an order of magnitude** faster (warm in OS page cache; cold disk not measured; do not quote a tight ratio) than replaying all `100k` WAL records from scratch into `FlatIndex`. Mapping and verifying IEEE `CRC32` over the entire `52.00 MB` sealed segment accounted for only `25.4–30.9 ms`.
2. **Exact disk footprint (`52,000,176 B` sealed) & `seal()` latency (`0.5–2.0 s` per `100k`):** A `100k`-vector segment at `dim = 128` occupies `52,000,068 B` (`64 B` header + `100,000 × (512 B + 8 B)` + `4 B` CRC trailer) plus a `92 B` `MANIFEST` and a `16 B` empty `v2` WAL (`52,000,176 B` total vs `54,100,016 B` in an unsealed `v2` WAL). Seal time spanned `0.50–1.99 s` across the 3 JVMs; the cause of this variance was not investigated.
3. **Search latency (`~8–12 ms/query` at `100k`, `dim = 128`) across `1, 4, 16, and 64` segments WHEN ALL ENTRIES ARE LIVE:** With `100,000` clean entries split across `1, 4, 16, or 64` segments and **zero dead slots** (`segLiveCount == entryCount` skips bitset checks), every query executes the exact same `100,000` `128d` SIMD distance computations, showing no measurable latency difference across `1..64` segments (`8.25–11.63 ms/query` overlaps run-to-run laptop variance). **Explicit limitation:** the cost of dead entries (deleted or shadowed vectors that remain on disk and are still scanned in `deadSlots` segments unless compaction removes them) was **not** measured; do not claim that segment count is free in general.
4. **Java heap cost of `liveSegMap` (`~102 B` per live ID measured at `100k`):** With `0` active entries in `FlatIndex`, opening the `100k`-entry sealed index retained `10,176,776 B` (~`9.71 MiB`, `101.8 B/live ID`) on the Java heap after `System.gc()`, reflecting boxed `Long` keys, boxed `Long` values, `HashMap$Node` objects, and bucket slots while float vectors remain mapped off-heap. The **`1M` figure (~`97 MiB`) is an arithmetic extrapolation**, not a direct measurement.
