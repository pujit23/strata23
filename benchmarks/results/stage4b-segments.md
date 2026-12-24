# STRATA Stage 4b Segmented Durable Index Measurements & Crash Gate (`WP4`)

## Environment & Measurement Conditions

- **Date:** `2026-12-24`
- **Commit Benchmarked:** `b346760` (`stage-4b/segments`) + [SegmentReport.java](../../strata-storage/src/test/java/tech/pujit/strata/storage/segment/SegmentReport.java) (`97 / 100` strict lines)
- **Build Command:**
  `.\gradlew.bat :strata-core:jar :strata-storage:jar :strata-storage:testClasses --no-daemon --console=plain`
- **Benchmark Command (`3` separate JVMs in `%TEMP%\strata-seg-wp4b` outside OneDrive, deleted afterward):**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe -Djava.io.tmpdir=%TEMP%\strata-seg-wp4b\tmp --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp "%TEMP%\strata-seg-wp4b\classes;%TEMP%\strata-seg-wp4b\strata-storage-0.1.0.jar;%TEMP%\strata-seg-wp4b\strata-core-0.1.0.jar" tech.pujit.strata.storage.segment.SegmentReport`
- **CPU:** `Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz`
- **OS:** `Microsoft Windows 11 Pro` (`10.0.26300`)
- **JDK:** Eclipse Temurin OpenJDK `25.0.4.1+1-LTS` (`-Xmx1g`, `maxHeapMiB = 1024`, `FloatVector.SPECIES_PREFERRED` = `256` bits AVX2)
- **Disk (`Get-PhysicalDisk`):** `ESSENCORE SATA SSD` (`MediaType = SSD`, `BusType = SATA`, `512,110,190,592 B`)
- **System State:** Plugged in (AC power), Windows "Best performance" mode, heavy apps closed, OneDrive sync paused, hands off during execution.
- **OS Cache & Single-Laptop Scope Limitation:** All open, CRC-verify, seal, and search measurements below are from **this one laptop and SATA SSD** (`i5-8250U` / `ESSENCORE SATA SSD`) and ran on **files warm in the OS page cache** (written moments earlier in the same JVM; cold-disk latency was not measured). Run-to-run SSD flush and thermal/CPU variance on a thin laptop is large (`seal()` spanned `503–1,990 ms` and search spanned `8.25–11.63 ms/query`), so do not quote tight ratios. These measurements are ungated.

---

## Stage 4b Crash Gate (`SegmentCrashTest`, Run in `%TEMP%`)

Verified at `b346760` (`281` total repo tests passing: `252` `strata-core`, `29` `strata-storage`; `0` failures, `0` skips; `[SEG-CRASH-TIME]` total `23.400 s` < `60 s` target):

| Criterion | Verified Scope | Observed Time | Verdict |
|---|---|---:|---|
| **S1 / S2 (`testS1S2CommitPointTableAndEveryByteTempTruncations`)** | Full Seal Commit-Point Table (`S0`–`S8`), Condition-2 lingering `W1` skip + `W2` `0..15 B` prefix truncations, every-byte truncation of `seg-000002.seg.tmp` & `MANIFEST.tmp`, parity vs `FlatIndex` (`WalRecoveryDurableIndexTest` also asserts exact `res.recordsReplayed() == 2` pre-checkpoint skip count) | `8.568s` | **PASS** |
| **S3 (`testS3BitFlipsMissingSegmentAndOrphans`)** | Every-byte `XOR 0x01` flips of committed `.seg` and `MANIFEST` (`IOException`), missing listed `.seg` (`IOException`), unlisted `.seg` cleanup, leftover `.tmp` cleanup | `4.208s` | **PASS** |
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

1. **Checkpointed `open()` avoids `~90%` of WAL replay work (`144.8 ms` vs `1,603.5 ms` warm):** Opening `90k` sealed vectors plus `10k` unsealed WAL records ran roughly an order of magnitude faster (`~9×–14×` across the three runs, warm in OS page cache; cold disk not measured) than replaying all `100k` WAL records from scratch into `FlatIndex`. Mapping and verifying IEEE `CRC32` over the entire `52.00 MB` sealed segment accounted for only `25.4–30.9 ms`.
2. **Exact disk footprint (`52,000,176 B` sealed) & `force(true)` seal variance (`503–1,990 ms`):** A `100k`-vector segment at `dim = 128` occupies `52,000,068 B` (`64 B` header + `100,000 × (512 B + 8 B)` + `4 B` CRC trailer) plus a `92 B` `MANIFEST` and a `16 B` empty `v2` WAL (`52,000,176 B` total vs `54,100,016 B` in an unsealed `v2` WAL). Seal wall time swung from `503 ms` to `1,990 ms` across JVMs due to SATA SSD `FileChannel.force(true)` flush jitter.
3. **Why `1..64` clean segments look flat within laptop noise (`~8.3–11.6 ms/query`):** With `100,000` clean entries split across `1, 4, 16, or 64` segments and **zero dead slots** (`segLiveCount == entryCount` skips bitset checks), every query executes the exact same `100,000` `128d` SIMD distance computations. The extra per-segment loop and top-`10` heap merges (`<= 640` candidates) are smaller than run-to-run CPU/thermal variation on this laptop (`8.25–11.63 ms/query`), so no tight segmentation penalty ratio should be claimed here. (Without compaction, workloads with heavy overwrites or deletes still retain shadowed/deleted vectors on disk and `liveSegMap` until compaction is added in Stage 4c.)
4. **Java heap cost of `liveSegMap` (`~9.71 MiB` / `~101.8 B` per live ID at `100k`):** With `0` active entries in `FlatIndex`, opening the `100k`-entry sealed index retained `10,176,776 B` (`~101.8 B/live ID`) on the Java heap after `System.gc()`. That reflects boxed `Long` keys, boxed `Long` values, `HashMap$Node` objects, and the hash table array (~`10×` higher than raw off-heap pointers), meaning `1M` live IDs would linearly extrapolate to roughly `~97 MiB` on heap (not directly measured; vector floats stay mapped off-heap).
