# STRATA Stage 1 Baseline Benchmarks

## Environment & Measurement Conditions

- **Date:** 2026-12-06 (WP2 baseline), 2026-12-07 (WP3 A/B comparison)
- **WP2 Command:** `.\gradlew.bat :strata-core:jmh --no-daemon --console=plain`
- **WP3 A/B Command:** `java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -jar <jmh-A|B.jar> FlatIndexSearchBenchmark -bm avgt -tu ms -f 3 -wi 5 -w 1s -i 10 -r 1s -jvmArgs "--add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g"`
- **CPU:** Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz
- **OS:** Microsoft Windows 11 Pro
- **JDK:** Eclipse Temurin OpenJDK 25.0.4.1+1-LTS (`25.0.4.1`)
- **`FloatVector.SPECIES_PREFERRED` Bit Size:** `256` bits (8 float lanes, AVX2)
- **Power State:** Plugged in (AC power, `Win32_Battery.BatteryStatus = 2`); WP3 A/B run executed in Windows "Best performance" mode with heavy apps closed and OneDrive sync paused
- **JMH Settings:** JMH `1.37`, fixed seed (`Random(42L)`), JVM options `--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g`; WP2 used 3 warmup (1 s), 5 measurement (1 s), 2 forks (`Cnt = 10`); WP3 A/B used 5 warmup (1 s), 10 measurement (1 s), 3 forks (`Cnt = 30`)

---

## WP2 Baseline (On-Heap `FlatIndex` + `VectorDistance` vs `ScalarDistance`)

```text
Benchmark                             (dimension)   (function)  (scenario)   Mode  Cnt     Score     Error   Units
FlatIndexSearchBenchmark.searchTop10          N/A          N/A   128:10000  thrpt   10     1.264 ±   0.347  ops/ms
FlatIndexSearchBenchmark.searchTop10          N/A          N/A  128:100000  thrpt   10     0.121 ±   0.029  ops/ms
FlatIndexSearchBenchmark.searchTop10          N/A          N/A   768:10000  thrpt   10     0.277 ±   0.023  ops/ms
DistanceBenchmark.scalarDistance              128    EUCLIDEAN         N/A   avgt   10   185.566 ±  48.474   ns/op
DistanceBenchmark.scalarDistance              128       COSINE         N/A   avgt   10   212.315 ±  30.942   ns/op
DistanceBenchmark.scalarDistance              128  DOT_PRODUCT         N/A   avgt   10   156.616 ±  10.800   ns/op
DistanceBenchmark.scalarDistance              768    EUCLIDEAN         N/A   avgt   10  1405.690 ± 458.421   ns/op
DistanceBenchmark.scalarDistance              768       COSINE         N/A   avgt   10  1780.934 ± 899.610   ns/op
DistanceBenchmark.scalarDistance              768  DOT_PRODUCT         N/A   avgt   10  1195.297 ± 122.358   ns/op
DistanceBenchmark.simdDistance                128    EUCLIDEAN         N/A   avgt   10    31.476 ±   5.412   ns/op
DistanceBenchmark.simdDistance                128       COSINE         N/A   avgt   10    38.873 ±   3.494   ns/op
DistanceBenchmark.simdDistance                128  DOT_PRODUCT         N/A   avgt   10    54.711 ±  29.720   ns/op
DistanceBenchmark.simdDistance                768    EUCLIDEAN         N/A   avgt   10   262.626 ± 135.656   ns/op
DistanceBenchmark.simdDistance                768       COSINE         N/A   avgt   10   259.879 ±  56.087   ns/op
DistanceBenchmark.simdDistance                768  DOT_PRODUCT         N/A   avgt   10   225.592 ±  45.239   ns/op
FlatIndexSearchBenchmark.searchTop10          N/A          N/A   128:10000   avgt   10     0.970 ±   0.229   ms/op
FlatIndexSearchBenchmark.searchTop10          N/A          N/A  128:100000   avgt   10    10.379 ±   1.936   ms/op
FlatIndexSearchBenchmark.searchTop10          N/A          N/A   768:10000   avgt   10     4.206 ±   0.412   ms/op
```

### Plain-Words Reading (WP2)
1. The 256-bit Vector API kernels outperform the scalar reference across all tested metrics and dimensions, delivering roughly 2–9x lower latency at 128d and roughly 2–15x lower latency at 768d within JMH error margins.
2. Exact brute-force `FlatIndex` search scales linearly with `N * dim`, taking ~0.97 ms (`1.264 ± 0.347 ops/ms`) at `128d x 10k`, ~4.21 ms (`0.277 ± 0.023 ops/ms`) at `768d x 10k`, and ~10.38 ms (`0.121 ± 0.029 ops/ms`) at `128d x 100k`.
3. Note that WP2 single-run error bars (`±` 6.9%–54.3%) reflect background Windows/OneDrive activity; see the interleaved A/B protocol below for controlled WP3 comparison.

---

## WP3 A/B Interleaved Comparison (On-Heap A `3c87ede` vs. Off-Heap B `MemorySegment`)

Run order: **A, B, B, A** back-to-back (`FlatIndexSearchBenchmark.searchTop10`, `avgt`, `ms/op`, `Cnt = 30`).

### Raw Runs
```text
Run     Scenario    Mode  Cnt  Score   Error  Units
run1-A  128:10000   avgt   30  0.659 ± 0.078  ms/op
run1-A  128:100000  avgt   30  8.916 ± 1.240  ms/op
run1-A  768:10000   avgt   30  3.563 ± 0.148  ms/op

run2-B  128:10000   avgt   30  0.669 ± 0.047  ms/op
run2-B  128:100000  avgt   30  9.181 ± 1.416  ms/op
run2-B  768:10000   avgt   30  3.402 ± 0.307  ms/op

run3-B  128:10000   avgt   30  0.616 ± 0.040  ms/op
run3-B  128:100000  avgt   30  7.239 ± 0.490  ms/op
run3-B  768:10000   avgt   30  3.107 ± 0.151  ms/op

run4-A  128:10000   avgt   30  0.568 ± 0.027  ms/op
run4-A  128:100000  avgt   30  7.332 ± 0.295  ms/op
run4-A  768:10000   avgt   30  3.488 ± 0.188  ms/op
```

### Mean Comparison & Mechanical Gate (`delta = (B - A) / A`)

| Scenario | Mean A (`ms/op`) | Mean B (`ms/op`) | `|B - A|` (`ms/op`) | `delta` | Combined Error `sqrt(errA² + errB²)` | Gate Result |
|---|---:|---:|---:|---:|---:|---|
| `128:10000` | `0.614` | `0.643` | `0.029` | `+4.73%` | `0.052` | **PASS** (`≤ 5%` and `< combined error`) |
| `128:100000` | `8.124` | `8.210` | `0.086` | `+1.06%` | `0.984` | **PASS** (`≤ 5%` and `< combined error`) |
| `768:10000` | `3.526` | `3.255` | `0.271` | `-7.69%` | `0.209` | **PASS** (7.69% faster off-heap) |

*(Combined errors computed from the two-run means of each variant: $\text{err}_A = \frac{1}{2}\sqrt{e_{A1}^2 + e_{A4}^2}$, $\text{err}_B = \frac{1}{2}\sqrt{e_{B2}^2 + e_{B3}^2}$.)*

### Plain-Words Reading (WP3)
1. Under controlled interleaved **A, B, B, A** measurement, contiguous off-heap `MemorySegment` storage matches on-heap `FlatIndex` latency within noise at `128:10000` (`+4.73%`, within `0.052 ms` combined error) and `128:100000` (`+1.06%`).
2. At `768:10000`, contiguous off-heap storage is `7.69%` faster (`3.255` vs `3.526 ms/op`), reflecting sequential memory locality across 768-dimensional vectors without per-vector heap object headers.
3. All three scenarios pass the WP3 `+5%` max-slowdown performance gate (`delta <= +5%` or `|B - A| < combined error`).

### Reading the Numbers
The first WP2 run was taken under noisy conditions: the same on-heap code measured `0.614` / `8.124` / `3.526 ms/op` in the later A runs, versus `0.970` / `10.379` / `4.206 ms/op` in the first run. The interleaved A/B table is therefore the reliable reference. Comparing off-heap versus on-heap, latency is within about 5% at 128 dimensions (`+4.7%` at 10k vectors, `+1.1%` at 100k, both inside combined error) and about 8% faster (`-7.7%`) at 768 dimensions—there is no claim of a general speedup. All numbers are from one laptop (`Intel(R) Core(TM) i5-8250U`) and are only comparable to each other within this environment.
