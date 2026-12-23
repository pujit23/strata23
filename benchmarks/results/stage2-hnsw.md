# STRATA Stage 2 HNSW Benchmarks (`WP4`)

## Summary

- **Uniform Random Gate (`N = 100,000, dim = 128, EUCLIDEAN`):** **FAIL** (best recall `0.6712` tie-aware / `0.6705` plain at `efSearch = 256`, `4.22x` `FlatIndex` QPS).
- **Synthetic Clustered Diagnostic (`100` clusters, single run):** `0.9878` Recall@10 at `34.50x` `FlatIndex` QPS (`efSearch = 64`; diagnostic only, not a gate pass).
- **SIFT1M `100k` Prefix (`1,000` queries, `FlatIndex`-over-prefix reference, `-Xmx1g`):** **PASS** at `efSearch = 32` (`0.9528` Recall@10 — narrow margin above `0.95`; `efSearch = 64` gives `0.9883`; `21.99x–62.02x` across 3 runs, mean `47.39x`). The owner accepted this SIFT1M run as the Stage 2 gate (while recording that the original gate text was defined on synthetic data).

---

## Environment & Measurement Conditions

- **Date:** `2026-12-09`
- **Build Command (run in `%TEMP%\strata-wp4` outside OneDrive):** `.\gradlew.bat :strata-core:jmhJar --no-daemon --console=plain`
- **Run Command:**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp strata-core-0.1.0-jmh.jar tech.pujit.strata.core.bench.RecallQpsReport <M> <efConstruction> 100000 1000 128 42`
- **CPU:** `Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz` (4 cores, 8 logical processors)
- **OS:** `Microsoft Windows 11 Pro 10.0.26300 (64-bit)`
- **JDK:** Eclipse Temurin OpenJDK `25.0.4.1+1-LTS`
- **`FloatVector.SPECIES_PREFERRED` Bit Size:** `256` bits (`8` float lanes, AVX2)
- **Power / System State:** Plugged in (AC power), Windows "Best performance" mode, heavy apps closed, OneDrive sync paused, single-threaded execution (`-Xmx1g`).
- **Dataset:** **Synthetic uniform random `float[-1, 1]`** (`N = 100,000`, `dim = 128`, `1,000` queries, `topK = 10`, `EUCLIDEAN`, fixed seed `42L`). **This is NOT SIFT-1M and NOT representative of clustered real-world embeddings.**
- **Single-Machine Limitation:** All absolute latencies, throughput (QPS), and sample standard deviations reflect one laptop CPU (`i5-8250U`); ratios and means are comparable only within this environment.

---

## Stage 2 Performance Gate Verdict

- **Unchanged Gate:** Single-threaded on `N = 100,000, dim = 128, EUCLIDEAN`, achieve **mean `Recall@10 >= 0.95`** at some `efSearch` in `{16, 32, 64, 128, 256}` AND **mean `QPS >= 5.0x` `FlatIndex` QPS** at that setting.
- **Verdict:** **FAIL** on both Baseline (`6da4b10`) and Optimization Attempt 1 (`e5476f0`).
  - Maximum mean recall in the sweep is **`0.6712`** tie-aware (**`0.6705`** plain) at `efSearch = 256`, below `0.95`.
  - Mean speedup vs `FlatIndex` at `efSearch = 256` is **`4.22x`**, below `5.0x`.
  - Empirical root-cause measurement (`efSearch = 256..2048` on `200` queries) shows `128`-dimensional i.i.d. uniform noise lacks cluster structure and needs `efSearch = 2048` (`0.9690` recall) to clear `0.95`, where HNSW drops to `0.87x` `FlatIndex` QPS (`126.69` vs `145.74` QPS).

---

## Baseline Gate Configuration (`6da4b10` — `PriorityQueue<NodeDist>`)

Config: `M = 16, efConstruction = 200, N = 100,000, dim = 128, queries = 1,000, EUCLIDEAN, seed = 42` across 3 separate JVMs.

### Individual Runs (`6da4b10`)

- **Run 1:** HNSW build `136562.90 ms` | FlatIndex `141.27 QPS` (`7.0787 ms`)
  - `ef=16`: tie `0.1325`, plain `0.1320`, `3233.54 QPS` (`0.3093 ms`, `22.89x`)
  - `ef=32`: tie `0.2229`, plain `0.2224`, `2559.84 QPS` (`0.3906 ms`, `18.12x`)
  - `ef=64`: tie `0.3465`, plain `0.3459`, `1750.00 QPS` (`0.5714 ms`, `12.39x`)
  - `ef=128`: tie `0.5041`, plain `0.5033`, `1328.20 QPS` (`0.7529 ms`, `9.40x`)
  - `ef=256`: tie `0.6712`, plain `0.6705`, `472.05 QPS` (`2.1184 ms`, `3.34x`)
- **Run 2:** HNSW build `128624.10 ms` | FlatIndex `112.18 QPS` (`8.9143 ms`)
  - `ef=16`: tie `0.1325`, plain `0.1320`, `4465.08 QPS` (`0.2240 ms`, `39.80x`)
  - `ef=32`: tie `0.2229`, plain `0.2224`, `3626.65 QPS` (`0.2757 ms`, `32.33x`)
  - `ef=64`: tie `0.3465`, plain `0.3459`, `1648.44 QPS` (`0.6066 ms`, `14.69x`)
  - `ef=128`: tie `0.5041`, plain `0.5033`, `946.14 QPS` (`1.0569 ms`, `8.43x`)
  - `ef=256`: tie `0.6712`, plain `0.6705`, `595.72 QPS` (`1.6787 ms`, `5.31x`)
- **Run 3:** HNSW build `118281.96 ms` | FlatIndex `167.18 QPS` (`5.9816 ms`)
  - `ef=16`: tie `0.1325`, plain `0.1320`, `4071.29 QPS` (`0.2456 ms`, `24.35x`)
  - `ef=32`: tie `0.2229`, plain `0.2224`, `3383.81 QPS` (`0.2955 ms`, `20.24x`)
  - `ef=64`: tie `0.3465`, plain `0.3459`, `2069.17 QPS` (`0.4833 ms`, `12.38x`)
  - `ef=128`: tie `0.5041`, plain `0.5033`, `1191.92 QPS` (`0.8390 ms`, `7.13x`)
  - `ef=256`: tie `0.6712`, plain `0.6705`, `669.27 QPS` (`1.4942 ms`, `4.00x`)

### Baseline Summary (Mean ± Sample SD, `n = 3`)

- **HNSW Build Time:** `127822.99 ± 9166.76 ms`
- **FlatIndex QPS:** `140.21 ± 27.52` (`7.3249 ± 1.4818 ms/query`)

| `efSearch` | Tie-Aware Recall@10 | Plain Recall@10 | HNSW QPS (Mean ± SD) | Speedup vs Flat (Mean ± SD) |
|---:|---:|---:|---:|---:|
| 16 | 0.1325 ± 0.0000 | 0.1320 ± 0.0000 | 3923.30 ± 628.97 | 29.01x ± 9.37x |
| 32 | 0.2229 ± 0.0000 | 0.2224 ± 0.0000 | 3190.10 ± 559.16 | 23.56x ± 7.67x |
| 64 | 0.3465 ± 0.0000 | 0.3459 ± 0.0000 | 1822.54 ± 219.54 | 13.15x ± 1.33x |
| 128 | 0.5041 ± 0.0000 | 0.5033 ± 0.0000 | 1155.42 ± 193.63 | 8.32x ± 1.14x |
| 256 | 0.6712 ± 0.0000 | 0.6705 ± 0.0000 | 579.01 ± 99.67 | 4.22x ± 1.00x |

*(Recall@10 is identical across runs (`± 0.0000`) because seed, graph, and queries are fixed, so the zero reflects determinism, not stability; recall sampling noise from 1,000 queries is not captured.)*

---

## Baseline Parameter Sweep (`M in {8, 16, 32}`, `efConstruction in {100, 200}`)

Single JVM per configuration on `N = 100,000, dim = 128, queries = 1,000, EUCLIDEAN, seed = 42` (`M=16, efC=200` shows the 3-run baseline mean above):

| `M` | `efConstruction` | Build Time (ms) | Flat QPS | `ef=16` Recall / Speedup | `ef=32` Recall / Speedup | `ef=64` Recall / Speedup | `ef=128` Recall / Speedup | `ef=256` Recall / Speedup |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 8 | 100 | 46626.35 | 114.84 | 0.0709 / 67.75x (7780.82) | 0.1180 / 49.77x (5715.19) | 0.1830 / 29.26x (3359.78) | 0.2774 / 13.83x (1587.98) | 0.3987 / 5.80x (666.49) |
| 8 | 200 | 82035.63 | 145.65 | 0.0699 / 75.77x (11035.37) | 0.1140 / 47.75x (6954.63) | 0.1889 / 24.22x (3528.02) | 0.2895 / 10.33x (1504.09) | 0.4193 / 7.26x (1057.24) |
| 16 | 100 | 93505.19 | 159.18 | 0.1313 / 39.13x (6229.32) | 0.2169 / 26.42x (4205.53) | 0.3339 / 10.93x (1739.44) | 0.4766 / 6.41x (1019.83) | 0.6368 / 3.73x (592.96) |
| 16 | 200 *(mean, n=3)* | 127822.99 | 140.21 | 0.1325 / 29.01x (3923.30) | 0.2229 / 23.56x (3190.10) | 0.3465 / 13.15x (1822.54) | 0.5041 / 8.32x (1155.42) | 0.6712 / 4.22x (579.01) |
| 32 | 100 | 145252.18 | 167.05 | 0.2153 / 26.03x (4348.87) | 0.3426 / 16.31x (2724.74) | 0.5088 / 9.13x (1524.43) | 0.6868 / 5.11x (853.72) | 0.8479 / 2.49x (416.70) |
| 32 | 200 | 217607.91 | 177.72 | 0.2227 / 25.01x (4444.91) | 0.3638 / 14.32x (2544.25) | 0.5231 / 8.30x (1475.49) | 0.7110 / 4.81x (854.05) | 0.8700 / 2.55x (453.13) |

*(Recall values shown in the sweep table are tie-aware `Recall@10`; plain `recallAtK` tracked within `0.0000–0.0006` of tie-aware recall across all configurations.)*

---

## JFR Profiling & Optimization Attempt 1 (`e5476f0` — Primitive Binary Heaps)

### 1. Profiling Findings (`profile.jfr` on `N=20,000, dim=128, M=16, efC=200`)

- **Top CPU consumers:** `VectorDistance.squaredEuclidean` (`57.28%`), `java.util.PriorityQueue` sift methods + `HnswIndex.compareCandidate` + `ComparableTimSort` (`32.28%` combined).
- **Top allocations:** `HnswIndex$NodeDist` (`57.77%`) + `Object[]` (`29.75%`) = **`87.52%`** of allocation pressure.
- **Graph connectivity check (`N=20,000, M=16, M0=32`):** layer-0 degree `mean = 23.29`, `min = 5`, `max = 32`, `zeroDeg = 0` — graph sparsity was not the recall bottleneck.

### 2. Optimization Attempt 1 (`e5476f0`)

- **Change:** Replaced `PriorityQueue<NodeDist>` and `ComparableTimSort` in `HnswIndex.searchLayer` with reusable primitive binary heaps (`candN`/`candD` min-heap and `resN`/`resD` max-heap) + in-place descending heapsort extraction, removing all `NodeDist` allocations from `search()` (`+31` net `src/main` lines; `429 / 450` cumulative Stage 2 lines).
- **Post-Attempt 1 JFR (`attempt1.jfr`):** `VectorDistance.squaredEuclidean` share rose to `68.60%` of CPU, with `siftUp`/`siftDown`/`higher` down to `21.57%` combined and zero `NodeDist` allocations during queries (`search()`).

### Individual Runs (`e5476f0`)

- **Run 1:** HNSW build `100530.56 ms` | FlatIndex `185.24 QPS` (`5.3984 ms`)
  - `ef=16`: tie `0.1325`, plain `0.1320`, `8254.71 QPS` (`0.1211 ms`, `44.56x`)
  - `ef=32`: tie `0.2229`, plain `0.2224`, `4898.63 QPS` (`0.2041 ms`, `26.44x`)
  - `ef=64`: tie `0.3465`, plain `0.3459`, `2837.11 QPS` (`0.3525 ms`, `15.32x`)
  - `ef=128`: tie `0.5041`, plain `0.5033`, `1556.35 QPS` (`0.6425 ms`, `8.40x`)
  - `ef=256`: tie `0.6712`, plain `0.6705`, `828.49 QPS` (`1.2070 ms`, `4.47x`)
- **Run 2:** HNSW build `102071.01 ms` | FlatIndex `187.73 QPS` (`5.3269 ms`)
  - `ef=16`: tie `0.1325`, plain `0.1320`, `8130.73 QPS` (`0.1230 ms`, `43.31x`)
  - `ef=32`: tie `0.2229`, plain `0.2224`, `4841.11 QPS` (`0.2066 ms`, `25.79x`)
  - `ef=64`: tie `0.3465`, plain `0.3459`, `2831.68 QPS` (`0.3531 ms`, `15.08x`)
  - `ef=128`: tie `0.5041`, plain `0.5033`, `1534.75 QPS` (`0.6516 ms`, `8.18x`)
  - `ef=256`: tie `0.6712`, plain `0.6705`, `736.75 QPS` (`1.3573 ms`, `3.92x`)
- **Run 3:** HNSW build `103259.93 ms` | FlatIndex `181.04 QPS` (`5.5237 ms`)
  - `ef=16`: tie `0.1325`, plain `0.1320`, `7976.73 QPS` (`0.1254 ms`, `44.06x`)
  - `ef=32`: tie `0.2229`, plain `0.2224`, `4723.05 QPS` (`0.2117 ms`, `26.09x`)
  - `ef=64`: tie `0.3465`, plain `0.3459`, `2499.41 QPS` (`0.4001 ms`, `13.81x`)
  - `ef=128`: tie `0.5041`, plain `0.5033`, `1539.34 QPS` (`0.6496 ms`, `8.50x`)
  - `ef=256`: tie `0.6712`, plain `0.6705`, `771.88 QPS` (`1.2955 ms`, `4.26x`)

### Attempt 1 Summary (Mean ± Sample SD, `n = 3`)

- **HNSW Build Time:** `101953.83 ± 1368.45 ms` (`-20.2%` vs baseline mean)
- **FlatIndex QPS:** `184.67 ± 3.38` (`5.4163 ± 0.0996 ms/query`)

| `efSearch` | Tie-Aware Recall@10 | Plain Recall@10 | HNSW QPS (Mean ± SD) | vs Baseline QPS | Speedup vs Flat (Mean ± SD) |
|---:|---:|---:|---:|---:|---:|
| 16 | 0.1325 ± 0.0000 | 0.1320 ± 0.0000 | 8120.72 ± 139.26 | +107.0% | 43.98x ± 0.63x |
| 32 | 0.2229 ± 0.0000 | 0.2224 ± 0.0000 | 4820.93 ± 89.51 | +51.1% | 26.11x ± 0.33x |
| 64 | 0.3465 ± 0.0000 | 0.3459 ± 0.0000 | 2722.73 ± 193.42 | +49.4% | 14.74x ± 0.81x |
| 128 | 0.5041 ± 0.0000 | 0.5033 ± 0.0000 | 1543.48 ± 11.38 | +33.6% | 8.36x ± 0.16x |
| 256 | 0.6712 ± 0.0000 | 0.6705 ± 0.0000 | 779.04 ± 46.29 | +34.5% | 4.22x ± 0.28x |

*(Recall@10 is identical across runs (`± 0.0000`) because seed, graph, and queries are fixed, so the zero reflects determinism, not stability; recall sampling noise from 1,000 queries is not captured.)*

---

## High-`efSearch` Root-Cause Diagnostic (One-Off 200-Query Run, Attempt 1 Code)

*(Temporary outside-OneDrive diagnostic run against committed `e5476f0` — not a committed benchmark class.)*

`N = 100,000, dim = 128, M = 16, efConstruction = 200, EUCLIDEAN`, synthetic uniform `[-1, 1]` (`FlatIndex = 145.74 QPS`):

| `efSearch` | Plain Recall@10 | HNSW QPS | Speedup vs Flat |
|---:|---:|---:|---:|
| 256 | 0.6745 | 556.32 | 3.82x |
| 512 | 0.8190 | 368.29 | 2.53x |
| 1024 | 0.9020 | 226.01 | 1.55x |
| 1536 | 0.9455 | 175.75 | 1.21x |
| 2048 | 0.9690 | 126.69 | 0.87x |

---

## Diagnostic: Synthetic Clustered Data (Gaussian Mixture — Not Part of Stage 2 Gate)

Separate single-run diagnostic (`e5476f0` + `clustered` mode in `RecallQpsReport`) to distinguish curse of dimensionality on uniform random data from an implementation bug in `HnswIndex` (Stage 2 gate verdict above remains **FAIL** on uniform random data):

- **Command:** `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp strata-core-0.1.0-jmh.jar tech.pujit.strata.core.bench.RecallQpsReport 16 200 100000 1000 128 42 clustered` (built and run outside OneDrive)
- **Dataset:** **Synthetic clustered** Gaussian mixture (`100` clusters with `N(0, 1)` centroids and `intraStd = 0.25`, `N = 100,000`, `dim = 128`, `1,000` queries, `topK = 10`, `EUCLIDEAN`, seed `42L`; **NOT SIFT-1M**)
- **Config & Environment:** `M = 16, efConstruction = 200`, Temurin JDK `25.0.4.1+1-LTS`, `256`-bit SIMD, `i5-8250U` on AC power (`Best performance`, OneDrive paused)
- **HNSW Build Time:** `27926.69 ms` | **FlatIndex QPS:** `177.00` (`5.6497 ms/query`)

| `efSearch` | Tie-Aware Recall@10 | Plain Recall@10 | HNSW QPS | Mean Latency (ms) | Speedup vs Flat |
|---:|---:|---:|---:|---:|---:|
| 16 | 0.8004 | 0.8002 | 12889.59 | 0.0776 | 72.82x |
| 32 | 0.9313 | 0.9312 | 8523.09 | 0.1173 | 48.15x |
| 64 | 0.9878 | 0.9878 | 6106.08 | 0.1638 | 34.50x |
| 128 | 0.9982 | 0.9982 | 4225.07 | 0.2367 | 23.87x |
| 256 | 0.9998 | 0.9998 | 2916.50 | 0.3429 | 16.48x |

---

## Plain-Words Reading

1. Primitive binary heaps cleanly eliminated query-time `NodeDist`/`PriorityQueue` boxing and GC pressure, cutting HNSW build time by `20.2%` and boosting query QPS by `+34%` (`ef=256`) to `+107%` (`ef=16`), with bit-identical recall (`0.6712` tie-aware / `0.6705` plain at `ef=256`).
2. The Stage 2 gate (`>= 0.95` recall AND `>= 5x` Flat QPS) **still fails** at every tested `efSearch` on uniform random vectors: on `100,000` i.i.d. uniform `[-1, 1]` vectors in `128` dimensions, distance contrast vanishes (curse of dimensionality), forcing `efSearch = 2048` (`0.87x` Flat QPS) just to reach `0.9690` recall — and even doubling degree (`M=32`) stays below `0.95` (`0.8700` at `ef=256, 2.55x`).
3. On **synthetic clustered** 128D data (`100` Gaussian mixture clusters, `intraStd = 0.25`), the exact same `HnswIndex` reaches **`0.9878` recall@10 at `34.50x` `FlatIndex` QPS (`efSearch = 64`)** and **`0.9998` recall@10 at `16.48x` `FlatIndex` QPS (`efSearch = 256`)**, confirming the uniform-random gate failure is driven by unstructured random vector geometry rather than an HNSW bug. Stopping optimization after Attempt 1 (`1` of `3` attempts, `429 / 450` cumulative `src/main` lines).

---

## Real-Data SIFT1M Validation — Track A (`100k` Prefix Subset, `-Xmx1g`)

Real SIFT1M validation run against `e5476f0` (`HnswIndex` unchanged, `0` `src/main` changes) using streaming `FvecsReader` ingestion and `flat.close()` before building `HnswIndex` (original synthetic uniform-random Stage 2 gate **FAIL** above remains unchanged):

- **Date / Code:** `2026-12-10` on branch `stage-2b/sift` (`HnswIndex` from `8b9d725` / `e5476f0`)
- **Command (built & run in `%TEMP%\strata-sift` outside OneDrive):**
  `C:\Users\user\.gradle\jdks\eclipse_adoptium-25-amd64-windows.2\bin\java.exe --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp strata-core-0.1.0-jmh.jar tech.pujit.strata.core.bench.RecallQpsReport 16 200 100000 1000 128 42 sift C:\data\sift\sift`
- **Dataset:** Real **SIFT1M prefix subset** (`N = 100,000` vectors from `sift_base.fvecs`, first `1,000` queries from `sift_query.fvecs`, `dim = 128`, `EUCLIDEAN` L2², `M = 16`, `efConstruction = 200`, seed `42L`, `256`-bit SIMD, `-Xmx1g`).
- **Reference Used:** **`FlatIndex` exact top-10 reference** over the loaded `100,000`-vector prefix (not `sift_groundtruth.ivecs`, which applies only to the full `1,000,000` dataset).
- **Reader Self-Check:** `FvecsReaderVerifier` ran cleanly (`[FVECS-VERIFY] All 12 reader validation checks passed.`).

### Individual Runs (`n = 3` Separate JVMs)

- **Run 1:** HNSW build `48107.15 ms` | FlatIndex `140.30 QPS` (`7.1276 ms`)
  - `ef=16`: tie `0.8745`, plain `0.8744`, `13624.11 QPS` (`0.0734 ms`, `97.11x`)
  - `ef=32`: tie `0.9528`, plain `0.9528`, `8701.49 QPS` (`0.1149 ms`, `62.02x`)
  - `ef=64`: tie `0.9883`, plain `0.9883`, `4097.72 QPS` (`0.2440 ms`, `29.21x`)
  - `ef=128`: tie `0.9980`, plain `0.9980`, `2936.92 QPS` (`0.3405 ms`, `20.93x`)
  - `ef=256`: tie `0.9998`, plain `0.9998`, `1619.03 QPS` (`0.6177 ms`, `11.54x`)
- **Run 2:** HNSW build `45048.69 ms` | FlatIndex `162.22 QPS` (`6.1645 ms`)
  - `ef=16`: tie `0.8745`, plain `0.8744`, `4013.70 QPS` (`0.2491 ms`, `24.74x`)
  - `ef=32`: tie `0.9528`, plain `0.9528`, `3566.72 QPS` (`0.2804 ms`, `21.99x`)
  - `ef=64`: tie `0.9883`, plain `0.9883`, `2129.44 QPS` (`0.4696 ms`, `13.13x`)
  - `ef=128`: tie `0.9980`, plain `0.9980`, `1299.22 QPS` (`0.7697 ms`, `8.01x`)
  - `ef=256`: tie `0.9998`, plain `0.9998`, `1171.35 QPS` (`0.8537 ms`, `7.22x`)
- **Run 3:** HNSW build `46549.95 ms` | FlatIndex `121.53 QPS` (`8.2284 ms`)
  - `ef=16`: tie `0.8745`, plain `0.8744`, `11530.06 QPS` (`0.0867 ms`, `94.87x`)
  - `ef=32`: tie `0.9528`, plain `0.9528`, `7068.16 QPS` (`0.1415 ms`, `58.16x`)
  - `ef=64`: tie `0.9883`, plain `0.9883`, `4070.92 QPS` (`0.2456 ms`, `33.50x`)
  - `ef=128`: tie `0.9980`, plain `0.9980`, `2606.42 QPS` (`0.3837 ms`, `21.45x`)
  - `ef=256`: tie `0.9998`, plain `0.9998`, `1314.88 QPS` (`0.7605 ms`, `10.82x`)

### Track A Summary (Mean ± Sample SD, `n = 3`) & Gate Judgment

- **HNSW Build Time:** `46568.60 ± 1529.32 ms`
- **FlatIndex QPS:** `141.35 ± 20.37` (`7.1735 ± 1.0327 ms/query`)
- **Gate Result on SIFT1M Track A (`100k` prefix, `-Xmx1g`, judged on the means):** **PASS** at smallest passing **`efSearch = 32`** (`Recall@10 = 0.9528 >= 0.95` and `47.39x >= 5x` FlatIndex QPS; individual-run `ef=32` speedups ranged `21.99x–62.02x`).

| `efSearch` | Tie-Aware Recall@10 | Plain Recall@10 | HNSW QPS (Mean ± SD) | Mean Latency (ms ± SD) | Speedup vs Flat (Mean ± SD) |
|---:|---:|---:|---:|---:|---:|
| 16 | 0.8745 ± 0.0000 | 0.8744 ± 0.0000 | 9722.62 ± 5053.72 | 0.1364 ± 0.0978 | 72.24x ± 41.15x |
| 32 | 0.9528 ± 0.0000 | 0.9528 ± 0.0000 | 6445.46 ± 2623.41 | 0.1789 ± 0.0889 | 47.39x ± 22.08x |
| 64 | 0.9883 ± 0.0000 | 0.9883 ± 0.0000 | 3432.69 ± 1128.73 | 0.3197 ± 0.1298 | 25.28x ± 10.74x |
| 128 | 0.9980 ± 0.0000 | 0.9980 ± 0.0000 | 2280.85 ± 866.03 | 0.4980 ± 0.2363 | 16.80x ± 7.61x |
| 256 | 0.9998 ± 0.0000 | 0.9998 ± 0.0000 | 1368.42 ± 228.59 | 0.7440 ± 0.1189 | 9.86x ± 2.31x |

*(Recall@10 is identical across runs (`± 0.0000`) because seed, graph, and queries are fixed, so the zero reflects determinism, not stability; recall sampling noise from 1,000 queries is not captured.)*
