# STRATA Stage 3 Product Quantization Benchmarks (`WP4`)

## Environment & Measurement Conditions

- **Date:** `2026-12-23`
- **Commit Benchmarked:** `dde8873` (`stage-3/pq`)
- **Build Command (run in `%TEMP%\strata-wp4` outside OneDrive, deleted afterward):**
  `.\gradlew.bat :strata-core:jmhJar --no-daemon --console=plain`
- **Gate Run Command (`3` separate JVMs):**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp strata-core-0.1.0-jmh.jar tech.pujit.strata.core.bench.PqReport 100000 1000 100000 42 C:\data\sift\sift 16 100`
- **Full Sweep Command (`1` JVM, ungated):**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp strata-core-0.1.0-jmh.jar tech.pujit.strata.core.bench.PqReport 100000 1000 100000 42 C:\data\sift\sift 8,16,32 0,10,50,100,200`
- **CPU:** `Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz`
- **OS:** `Microsoft Windows 11 Pro 10.0.26300`
- **JDK:** Eclipse Temurin OpenJDK `25.0.4.1+1-LTS`
- **`FloatVector.SPECIES_PREFERRED` Bit Size:** `256` bits (AVX2)
- **Power / System State:** Plugged in (AC power), Windows "Best performance" mode, heavy apps closed, OneDrive sync paused, single-threaded execution (`-Xmx1g`).
- **Dataset & Reference:** **SIFT1M `100k` prefix** (`N = 100,000` vectors from `C:\data\sift\sift\sift_base.fvecs`, `dim = 128`, first `1,000` queries from `sift_query.fvecs`, `topK = 10`, `EUCLIDEAN` L2², `seed = 42L`), scored against `FlatIndex` exact top-10 over the loaded `100,000`-vector prefix (measured in the same JVM before closing `FlatIndex`). Full `1M` against `sift_groundtruth.ivecs` was not run.
- **Training Sample:** Trained on the **separate learn set** `C:\data\sift\sift\sift_learn.fvecs` (`trainSize = 100,000` vectors), not on the indexed base vectors.
- **Single-Laptop Limitation:** All timings and QPS figures reflect one laptop CPU (`i5-8250U`). Laptop thermal/scheduling run-to-run variation was substantial (`FlatIndex` spanned `80.74–175.94 QPS` across the `3` gate runs and `PqFlatIndex` spanned `148.04–312.55 QPS` on identical binaries), so speedups are only comparable within this environment and should be read as roughly `1.5x` to `2.5x` (per-run range `1.61x–2.43x`).

---

## Stage 3 Performance Gate Verdict (`n = 3` Separate JVMs)

Gate configuration: `SIFT1M 100k` prefix, `EUCLIDEAN`, `1,000` queries, `subvectors = 16`, `8` bits/code, `keepOriginals = true`, `R = 100`, single thread, `-Xmx1g`, judged on the means of `3` separate JVMs:

| Gate | Requirement | Measured Result (`n = 3`) | Verdict |
|---|---|---|---|
| **G1 Compression** | Stored code bytes `>= 16x` smaller than stored raw float storage (`size * dim * 4`) | **`32.00x`** (`1,600,000 B` stored codes vs `51,200,000 B` stored raw floats). Reported separately: `allocatedCodeBytes = 2,097,152 B` (`24.41x`), `codebookBytes = 131,072 B` (`29.58x` stored + codebook). *(Note: `keepOriginals = true` retains `51,200,000 B` stored / `67,108,864 B` allocated raw originals off-heap for re-ranking.)* | **PASS** |
| **G2 Accuracy** | Mean tie-aware `Recall@10` vs `FlatIndex >= 0.90` | **`0.9909`** tie-aware (`0.9909` plain); margin `+0.0909` above `0.90` (not narrow). Deterministic across runs because seed, learn set, base prefix, and queries are fixed. | **PASS** |
| **G3 Speed** | Mean of per-run QPS ratios (`PQ_QPS / Flat_QPS`) `>= 1.0x` | **Roughly `1.5x` to `2.5x`** (per-run range `1.61x–2.43x`; `FlatIndex` QPS varied `81–176` QPS across the `3` runs: `80.74`, `128.51`, `175.94`, and `PqFlatIndex` spanned `148.04–312.55` QPS) — all measured on `SIFT1M 100k` prefix, `FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread. | **PASS** |

> **Compression vs Total Memory & Codes-Only Tradeoff:** The `32.00x` compression ratio applies to the **code store only** (`1,600,000 B` stored codes vs `51,200,000 B` stored raw floats). With `keepOriginals = true`, `PqFlatIndex` also retains the raw float vectors off-heap (`51,200,000 B` stored / `67,108,864 B` allocated), so total memory is **not** reduced. Running in codes-only mode (`keepOriginals = false`, `R = 0`) saves that raw vector memory, but on `SIFT1M 100k` prefix (`FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread, single-JVM sweep) `Recall@10` drops to `0.63` (`0.6256`) at `M_pq = 16` and `0.77` (`0.7655`) at `M_pq = 32`, and `M_pq = 32` codes-only is slower than `FlatIndex` (`0.86x`).

### Individual Gate Runs (`subvectors = 16, R = 100, keepOriginals = true`)

- **Gate Scope & Variance (`n = 3` separate JVMs, `SIFT1M 100k` prefix, `FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread):** `trainMs = 157,359.62–198,995.08 ms`, `encodeRate = 13,797.9–16,048.6 vec/s`, `FlatIndex` varied `81–176` QPS (`80.74–175.94 QPS`), `PqFlatIndex` spanned `148.04–312.55 QPS`, and per-run `PQ / Flat` ratios spanned `1.61x–2.43x` (roughly `1.5x` to `2.5x`). Recall@10 was identically `0.9909` (tie-aware and plain) in all three runs.

| Run | Elapsed Wall (s) | Train Time (ms) | Encode (vec/s) | FlatIndex QPS | Flat Latency (ms) | PqFlatIndex QPS | PQ Latency (ms) | Recall@10 (Tie / Plain) | Per-Run Speedup |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 243.41 | 198995.08 | 13797.9 | 80.74 | 12.3855 | 148.04 | 6.7549 | 0.9909 / 0.9909 | 1.83x |
| 2 | 210.90 | 177167.48 | 15968.9 | 128.51 | 7.7818 | 312.55 | 3.1995 | 0.9909 / 0.9909 | 2.43x |
| 3 | 185.35 | 157359.62 | 16048.6 | 175.94 | 5.6838 | 282.39 | 3.5412 | 0.9909 / 0.9909 | 1.61x |

---

## Full Parameter Sweep (`subvectors in {8, 16, 32}` × `R in {0, 10, 50, 100, 200}`, Single JVM, Ungated)

Run in **one single JVM** (`SWEEP_ELAPSED_SEC = 673.95s`, `FlatIndex = 156.32 QPS` / `6.3972 ms/query`, `SIFT1M 100k` prefix, `FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread). Because this sweep is a single JVM run without thermal isolation per point, its QPS and speedup numbers are **indicative only** (for example, `M_pq = 16, R = 50` measuring `234.96 QPS` below `R = 100` at `250.28 QPS` is single-run noise). `R = 0` runs on a separate `keepOriginals = false` index (`N/A` printed for tie-aware recall since scores are approximate ADC distances); `R > 0` runs on `keepOriginals = true` via `search(query, 10, R)`.

### Storage, Codebook, Training, and Encode Throughput by `subvectors` (`rawStoredBytes = 51,200,000 B`)

| `M_pq` | `trainMs` | `encodeVecPerSec` | `storedCodeBytes` | `G1` (Stored) | `allocatedCodeBytes` | Alloc Ratio | `codebookBytes` | Stored + Codebook Ratio |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 8 | 101859.93 | 27620.9 | 800,000 | 64.00x | 1,048,576 | 48.83x | 131,072 | 54.99x |
| 16 | 158358.91 | 16675.8 | 1,600,000 | 32.00x | 2,097,152 | 24.41x | 131,072 | 29.58x |
| 32 | 247212.21 | 10027.1 | 3,200,000 | 16.00x | 4,194,304 | 12.21x | 131,072 | 15.37x |

### Accuracy and Search Speed Across `M_pq` and `R`

| `M_pq` | Shortlist `R` | Mode | Recall@10 (tie-aware) | Recall@10 (plain) | PQ QPS | Mean Latency (ms) | Speedup vs Flat (`156.32 QPS`) |
|---:|---:|---|---:|---:|---:|---:|---:|
| 8 | 0 | codes-only | N/A | 0.4139 | 507.40 | 1.9708 | 3.25x |
| 8 | 10 | rerank | 0.4141 | 0.4139 | 506.21 | 1.9755 | 3.24x |
| 8 | 50 | rerank | 0.7910 | 0.7907 | 475.59 | 2.1027 | 3.04x |
| 8 | 100 | rerank | 0.8990 | 0.8989 | 454.68 | 2.1993 | 2.91x |
| 8 | 200 | rerank | 0.9623 | 0.9623 | 433.00 | 2.3095 | 2.77x |
| 16 | 0 | codes-only | N/A | 0.6256 | 309.04 | 3.2358 | 1.98x |
| 16 | 10 | rerank | 0.6258 | 0.6256 | 271.56 | 3.6825 | 1.74x |
| 16 | 50 | rerank | 0.9603 | 0.9602 | 234.96 | 4.2561 | 1.50x |
| 16 | 100 | rerank | 0.9909 | 0.9909 | 250.28 | 3.9955 | 1.60x |
| 16 | 200 | rerank | 0.9982 | 0.9982 | 259.45 | 3.8543 | 1.66x |
| 32 | 0 | codes-only | N/A | 0.7655 | 134.12 | 7.4561 | 0.86x |
| 32 | 10 | rerank | 0.7657 | 0.7655 | 133.30 | 7.5020 | 0.85x |
| 32 | 50 | rerank | 0.9975 | 0.9975 | 215.59 | 4.6384 | 1.38x |
| 32 | 100 | rerank | 0.9997 | 0.9997 | 210.66 | 4.7470 | 1.35x |
| 32 | 200 | rerank | 1.0000 | 1.0000 | 203.64 | 4.9106 | 1.30x |

---

## Plain-Words Reading

1. **All three Stage 3 gates pass cleanly without any code optimization:** On `SIFT1M 100k` prefix (`FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread) at `M_pq = 16, R = 100` (`keepOriginals = true`), code-store compression is `32.00x` (`G1 >= 16x`), deterministic tie-aware `Recall@10` is `0.9909` (`G2 >= 0.90` with a `+0.0909` margin), and speedup vs `FlatIndex` is **roughly `1.5x` to `2.5x`** (per-run range `1.61x–2.43x`; `FlatIndex` varied `81–176` QPS across `3` JVMs; `G3 >= 1.0x`), leaving the `40`-line WP4 optimization reserve untouched.
2. **Code store vs total memory & codes-only tradeoff:** `32.00x` compression applies to the **code store only** (`1.6 MB` codes vs `51.2 MB` raw floats at `100k`). With `keepOriginals = true`, `PqFlatIndex` also keeps the raw vectors (`51.2 MB` stored off-heap), so total memory is not reduced. Codes-only mode (`keepOriginals = false`) saves that memory, but `Recall@10` on `SIFT1M 100k` prefix (`FlatIndex`-over-prefix reference, trained on separate `sift_learn.fvecs`, `256`-bit laptop, `-Xmx1g`, single thread, single-JVM sweep) drops to `0.63` (`0.6256`) at `M_pq = 16` and `0.77` (`0.7655`) at `M_pq = 32`, and `M_pq = 32` codes-only is slower than `FlatIndex` (`0.86x`). Exact re-ranking lifts `M_pq = 16` recall to `0.9603` at `R = 50` and `0.9909` at `R = 100`.
3. **Why `M_pq = 32` is slower than `M_pq = 16` and why training scales with `M_pq`:** At `M_pq = 32`, each query performs `32` dependent scalar table lookups per vector instead of `16`, losing to 256-bit SIMD L2² in raw throughput (`0.86x` in the `R = 0` single-JVM sweep, where QPS is indicative and affected by laptop thermal noise). Similarly, even though Lloyd k-means FLOP count is theoretically invariant to `M_pq`, real training time rose from `101.9s` (`M = 8`) to `247.2s` (`M = 32`) because per-subspace loop/branch and deduplication overhead scales linearly with `subvectors`.

## Known Limitations

- **Insert-only:** no `delete` or in-place vector updates in Stage 3.
- **`COSINE` unsupported:** asymmetric distance decomposition assumes additive subspace contributions (`IllegalArgumentException` for `COSINE`).
- **8-bit codes only:** `bitsPerCode` is fixed at `8` (`256` centroids per subspace).
- **No IVF coarse quantizer:** query scan still checks every vector's byte codes linearly.
- **Not thread-safe:** single-owner index with mutable off-heap buffers and reusable query scratch arrays.
- **Slow scalar training:** about `3–4` minutes for `100k` vectors (`157–199s` across the `3` gate runs at `M_pq = 16`, `247s` at `M_pq = 32`).
- **Validation scope:** validated on `SIFT1M 100k` prefix only (`FlatIndex`-over-prefix reference, `-Xmx1g`, single thread, `256`-bit laptop); full `1M` against `sift_groundtruth.ivecs` was not run.
