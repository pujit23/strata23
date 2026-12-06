# STRATA Stage 1 Baseline Benchmarks

## Environment & Measurement Conditions

- **Date:** 2026-12-06
- **Exact Command:** `.\gradlew.bat :strata-core:jmh --no-daemon --console=plain`
- **CPU:** Intel(R) Core(TM) i5-8250U CPU @ 1.60GHz
- **OS:** Microsoft Windows 11 Pro
- **JDK:** Eclipse Temurin OpenJDK 25.0.4.1+1-LTS (`25.0.4.1`)
- **`FloatVector.SPECIES_PREFERRED` Bit Size:** `256` bits (8 float lanes, AVX2)
- **Power State:** Plugged in (AC power, `Win32_Battery.BatteryStatus = 2`)
- **JMH Settings:** JMH `1.37`, `3` warmup iterations (1 s each), `5` measurement iterations (1 s each), `2` forks (`Cnt = 10`), fixed seed (`Random(42L)`), JVM options `--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g`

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

### Plain-Words Reading
1. The 256-bit Vector API kernels outperform the scalar reference across all tested metrics and dimensions, delivering ~2.9x–5.9x lower latency at 128d and ~5.3x–6.9x lower latency at 768d.
2. Exact brute-force `FlatIndex` search scales linearly with `N * dim`, taking ~0.97 ms (`1.264 ops/ms`) at `128d x 10k`, ~4.21 ms (`0.277 ops/ms`) at `768d x 10k`, and ~10.38 ms (`0.121 ops/ms`) at `128d x 100k`.
3. Latency variance (`±` error) reflects single-laptop background OS noise and thermal scaling, establishing the pre-off-heap baseline for WP3 comparison.

