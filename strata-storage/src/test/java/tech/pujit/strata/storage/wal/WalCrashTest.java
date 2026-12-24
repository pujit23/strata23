package tech.pujit.strata.storage.wal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WalCrashTest {

    @Test
    @DisplayName("C1: every-byte truncation over dim=8 (>=50 records) and dim=128 (~5 records) with post-recovery append")
    void testC1EveryByteTruncation() throws IOException {
        long startNs = System.nanoTime();
        Path workDir = Files.createTempDirectory("strata-c1-");
        try {
            runEveryByteTruncationSweep(workDir.resolve("d8"), 8, 54);
            runEveryByteTruncationSweep(workDir.resolve("d128"), 128, 6);
        } finally {
            deleteRecursively(workDir);
        }
        double elapsedSec = (System.nanoTime() - startNs) / 1e9;
        System.out.printf("[WAL-CRASH-TIME] C1=%.3fs%n", elapsedSec);
    }

    @Test
    @DisplayName("C2: last-record every-byte flip drops last record as torn tail; earlier-record corruption fails loudly")
    void testC2CorruptionLastRecordVsEarlierRecords() throws IOException {
        long startNs = System.nanoTime();
        Path workDir = Files.createTempDirectory("strata-c2-");
        try {
            int dim = 8;
            int totalRecords = 12;
            Path baseWal = workDir.resolve("base.wal");
            List<List<SearchResult>> snapshots = new ArrayList<>(totalRecords + 1);
            List<Long> endOffsets = new ArrayList<>(totalRecords + 1);
            float[] query = new float[]{1.0f, -1.0f, 0.5f, 0.0f, 2.0f, -2.0f, 0.25f, 0.75f};

            Random rng = new Random(1234L);
            try (FlatIndex ref = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
                 DurableFlatIndex writer = DurableFlatIndex.open(baseWal, dim, DistanceFunction.EUCLIDEAN, false)) {
                snapshots.add(ref.search(query, 10));
                endOffsets.add(8L);
                for (int i = 1; i <= totalRecords; i++) {
                    if (i % 4 == 0 && i < totalRecords) {
                        writer.delete(i - 2L);
                        ref.delete(i - 2L);
                    } else {
                        float[] vec = WalCrashChildMain.deterministicVector(dim, rng);
                        writer.add(i, vec);
                        ref.add(i, vec);
                    }
                    writer.sync();
                    snapshots.add(ref.search(query, 10));
                    endOffsets.add(Files.size(baseWal));
                }
            }

            byte[] full = Files.readAllBytes(baseWal);
            int lastStart = endOffsets.get(totalRecords - 1).intValue();
            List<SearchResult> beforeLast = snapshots.get(totalRecords - 1);

            // Flip every single byte of the last record -> torn-tail drop
            for (int b = lastStart; b < full.length; b++) {
                byte[] mutated = full.clone();
                mutated[b] ^= 0x01;
                Path testWal = workDir.resolve("last-" + b + ".wal");
                Files.write(testWal, mutated);
                try (DurableFlatIndex rec = DurableFlatIndex.open(testWal, dim, DistanceFunction.EUCLIDEAN, false)) {
                    assertThat(rec.nextLsn()).isEqualTo((long) totalRecords);
                    assertSearchEquivalent(rec.search(query, 10), beforeLast);
                }
            }

            // Flip bytes inside earlier records (length, lsn, type, payload, crc) -> loud IOException, never truncated
            int rec1Start = 8;
            int rec1End = endOffsets.get(1).intValue();
            int rec5Start = endOffsets.get(4).intValue();
            int recPenStart = endOffsets.get(totalRecords - 2).intValue();
            int[] earlierOffsets = {
                rec1Start, rec1Start + 3, rec1Start + 4, rec1Start + 12, rec1Start + 25, rec1End - 1,
                rec5Start + 2, rec5Start + 15, recPenStart + 3, recPenStart + 12
            };
            for (int off : earlierOffsets) {
                byte[] mutated = full.clone();
                mutated[off] ^= 0x01;
                Path testWal = workDir.resolve("mid-" + off + ".wal");
                Files.write(testWal, mutated);
                long origLen = mutated.length;
                assertThatThrownBy(() -> DurableFlatIndex.open(testWal, dim, DistanceFunction.EUCLIDEAN, false))
                    .isInstanceOf(IOException.class);
                assertThat(Files.size(testWal)).isEqualTo(origLen);
            }
        } finally {
            deleteRecursively(workDir);
        }
        System.out.printf("[WAL-CRASH-TIME] C2=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    @Test
    @DisplayName("C3: recovered index equals direct FlatIndex across random operation sequences and metrics")
    void testC3RandomSequenceEquivalence() throws IOException {
        long startNs = System.nanoTime();
        Path workDir = Files.createTempDirectory("strata-c3-");
        try {
            DistanceFunction[] funcs = {DistanceFunction.EUCLIDEAN, DistanceFunction.COSINE, DistanceFunction.DOT_PRODUCT};
            long[] seeds = {7L, 42L, 31415L};
            int dim = 16;
            for (DistanceFunction fn : funcs) {
                for (long seed : seeds) {
                    Random rng = new Random(seed);
                    Path walPath = workDir.resolve("eq-" + fn + "-" + seed + ".wal");
                    try (FlatIndex direct = new FlatIndex(dim, fn)) {
                        DurableFlatIndex durable = DurableFlatIndex.open(walPath, dim, fn, false);
                        try {
                            for (int step = 1; step <= 200; step++) {
                                long id = step % 17 == 0 ? 0L : rng.nextInt(50);
                                if (rng.nextInt(10) < 7) {
                                    float[] v = WalCrashChildMain.deterministicVector(dim, rng);
                                    direct.add(id, v);
                                    durable.add(id, v);
                                } else {
                                    assertThat(durable.delete(id)).isEqualTo(direct.delete(id));
                                }
                                if (step % 70 == 0) {
                                    durable.close();
                                    durable = DurableFlatIndex.open(walPath, dim, fn, false);
                                }
                            }
                        } finally {
                            durable.close();
                        }

                        try (DurableFlatIndex recovered = DurableFlatIndex.open(walPath, dim, fn, false)) {
                            assertThat(recovered.size()).isEqualTo(direct.size());
                            assertThat(recovered.nextLsn()).isEqualTo(201L);
                            for (int q = 0; q < 10; q++) {
                                float[] query = WalCrashChildMain.deterministicVector(dim, rng);
                                assertSearchEquivalent(recovered.search(query, 10), direct.search(query, 10));
                            }
                        }
                    }
                }
            }
        } finally {
            deleteRecursively(workDir);
        }
        System.out.printf("[WAL-CRASH-TIME] C3=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    @Test
    @DisplayName("C4/C5/C6: child JVM Process.destroyForcibly kill recovery rule and cross-JVM single-writer lock")
    void testC4ProcessKillAndC6CrossJvmLock() throws Exception {
        long startNs = System.nanoTime();
        String cp = System.getProperty("java.class.path");
        assertThat(cp).isNotBlank();
        String[] cpEntries = cp.split(java.util.regex.Pattern.quote(File.pathSeparator));
        System.out.printf(
            "[WAL-CHILD-CP] length=%d entries=%d hasStorage=%s hasCore=%s%n",
            cp.length(),
            cpEntries.length,
            cp.contains("strata-storage"),
            cp.contains("strata-core")
        );

        String javaBin = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        Path workDir = Files.createTempDirectory("strata-c4-");
        try {
            int dim = 16;
            int[] ackTargets = {5, 18, 35};
            for (int runIdx = 0; runIdx < ackTargets.length; runIdx++) {
                int targetAck = ackTargets[runIdx];
                Path walPath = workDir.resolve("kill-" + runIdx + ".wal");
                Process proc = new ProcessBuilder(
                    javaBin,
                    "--add-modules", "jdk.incubator.vector",
                    "--enable-native-access=ALL-UNNAMED",
                    "-cp", cp,
                    WalCrashChildMain.class.getName(),
                    walPath.toString(),
                    Integer.toString(dim),
                    "false",
                    "3",
                    "2000"
                ).redirectErrorStream(true).start();

                List<Long> printedLsns = new ArrayList<>();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("ACK:")) {
                            long ack = Long.parseLong(line.substring(4));
                            printedLsns.add(ack);
                            if (printedLsns.size() >= targetAck) {
                                proc.destroyForcibly();
                                break;
                            }
                        }
                    }
                    proc.waitFor(5, TimeUnit.SECONDS);
                    while (reader.ready() && (line = reader.readLine()) != null) {
                        if (line.startsWith("ACK:")) {
                            printedLsns.add(Long.parseLong(line.substring(4)));
                        }
                    }
                } finally {
                    if (proc.isAlive()) {
                        proc.destroyForcibly();
                        proc.waitFor(5, TimeUnit.SECONDS);
                    }
                }

                assertThat(printedLsns).hasSizeGreaterThanOrEqualTo(targetAck);
                long maxPrinted = printedLsns.get(printedLsns.size() - 1);

                // Rule (Gate A condition 3): child prints LSN only after append returns.
                // After Process.destroyForcibly, recovered log must contain every printed LSN
                // and may contain at most one extra record (append finished before println).
                // Note: process kill preserves OS-cached writes and does NOT simulate hardware power loss.
                try (DurableFlatIndex recovered = openWithLockRetry(walPath, dim)) {
                    long recoveredLastLsn = recovered.nextLsn() - 1L;
                    assertThat(recoveredLastLsn)
                        .isGreaterThanOrEqualTo(maxPrinted)
                        .isLessThanOrEqualTo(maxPrinted + 1L);

                    // Append after recovery continues exact gapless LSN (C5)
                    long nextAppended = recoveredLastLsn + 1L;
                    float[] extraVec = new float[dim];
                    extraVec[0] = 999.0f;
                    recovered.add(88_888L, extraVec);
                    assertThat(recovered.nextLsn()).isEqualTo(nextAppended + 1L);

                    try (FlatIndex direct = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
                        Random replayRng = new Random(90210L);
                        for (long step = 1; step <= recoveredLastLsn; step++) {
                            long pointId = step % 23;
                            if (step % 5 != 0) {
                                direct.add(pointId, WalCrashChildMain.deterministicVector(dim, replayRng));
                            } else {
                                direct.delete(pointId);
                            }
                        }
                        direct.add(88_888L, extraVec);
                        assertThat(recovered.size()).isEqualTo(direct.size());
                        float[] query = new float[dim];
                        assertSearchEquivalent(recovered.search(query, 10), direct.search(query, 10));
                    }
                }
            }

            // C6 cross-JVM single-writer lock check
            Path lockWal = workDir.resolve("cross-lock.wal");
            Process lockHolder = new ProcessBuilder(
                javaBin,
                "--add-modules", "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
                "-cp", cp,
                WalCrashChildMain.class.getName(),
                lockWal.toString(),
                "8",
                "false",
                "20",
                "500"
            ).redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(lockHolder.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                boolean ready = false;
                while ((line = reader.readLine()) != null) {
                    if ("READY".equals(line)) {
                        ready = true;
                        break;
                    }
                }
                assertThat(ready).isTrue();
                assertThatThrownBy(() -> DurableFlatIndex.open(lockWal, 8, DistanceFunction.EUCLIDEAN))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("locked");
            } finally {
                lockHolder.destroyForcibly();
                lockHolder.waitFor(5, TimeUnit.SECONDS);
            }
            try (DurableFlatIndex acquiredAfterKill = openWithLockRetry(lockWal, 8)) {
                assertThat(acquiredAfterKill.nextLsn()).isGreaterThanOrEqualTo(1L);
            }
        } finally {
            deleteRecursively(workDir);
        }
        System.out.printf("[WAL-CRASH-TIME] C4_C5_C6=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    private void runEveryByteTruncationSweep(Path dir, int dim, int totalOps) throws IOException {
        Files.createDirectories(dir);
        Path master = dir.resolve("master.wal");
        float[] query = new float[dim];
        List<List<SearchResult>> expectedResults = new ArrayList<>(totalOps + 1);
        List<Long> expectedSizes = new ArrayList<>(totalOps + 1);
        List<Long> boundaryOffsets = new ArrayList<>(totalOps + 1);

        Random rng = new Random(555L + dim);
        try (FlatIndex ref = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
             DurableFlatIndex writer = DurableFlatIndex.open(master, dim, DistanceFunction.EUCLIDEAN, false)) {
            expectedResults.add(ref.search(query, 10));
            expectedSizes.add(ref.size());
            boundaryOffsets.add(8L);
            for (int step = 1; step <= totalOps; step++) {
                long id = step % 17; // coprime to delete cadence 4 so deletes remove live IDs
                if (step % 4 == 0) {
                    writer.delete(id);
                    ref.delete(id);
                } else {
                    float[] vec = WalCrashChildMain.deterministicVector(dim, rng);
                    writer.add(id, vec);
                    ref.add(id, vec);
                }
                writer.sync();
                expectedResults.add(ref.search(query, 10));
                expectedSizes.add(ref.size());
                boundaryOffsets.add(Files.size(master));
            }
        }

        byte[] fullBytes = Files.readAllBytes(master);
        Path copy = dir.resolve("cut.wal");
        float[] appendVec = new float[dim];
        appendVec[0] = 777.0f;

        for (int cut = 0; cut <= fullBytes.length; cut++) {
            Files.write(copy, Arrays.copyOf(fullBytes, cut));
            int expectedComplete = 0;
            if (cut >= 8) {
                for (int k = 1; k < boundaryOffsets.size(); k++) {
                    if (cut >= boundaryOffsets.get(k)) {
                        expectedComplete = k;
                    } else {
                        break;
                    }
                }
            }
            try (DurableFlatIndex recovered = DurableFlatIndex.open(copy, dim, DistanceFunction.EUCLIDEAN, false)) {
                assertThat(recovered.nextLsn()).isEqualTo(expectedComplete + 1L);
                assertThat(recovered.size()).isEqualTo(expectedSizes.get(expectedComplete));
                assertSearchEquivalent(recovered.search(query, 10), expectedResults.get(expectedComplete));
                recovered.add(99_999L, appendVec);
                assertThat(recovered.nextLsn()).isEqualTo(expectedComplete + 2L);
            }
            try (DurableFlatIndex second = DurableFlatIndex.open(copy, dim, DistanceFunction.EUCLIDEAN, false)) {
                assertThat(second.nextLsn()).isEqualTo(expectedComplete + 2L);
                assertThat(second.search(appendVec, 1)).containsExactly(new SearchResult(99_999L, 0.0f));
            }
        }
    }

    // HotSpot Tier-1 vs Tier-4 FloatVector.reduceLanes(ADD) can differ by 1 ULP across invocations;
    // compare exact ordered pointIds and score within 1e-5 relative tolerance.
    private static void assertSearchEquivalent(List<SearchResult> actual, List<SearchResult> expected) {
        assertThat(actual).hasSameSizeAs(expected);
        for (int i = 0; i < expected.size(); i++) {
            SearchResult a = actual.get(i);
            SearchResult e = expected.get(i);
            assertThat(a.pointId()).isEqualTo(e.pointId());
            float tol = 1e-5f * Math.max(1.0f, Math.abs(e.score()));
            assertThat(Math.abs(a.score() - e.score())).isLessThanOrEqualTo(tol);
        }
    }

    private static DurableFlatIndex openWithLockRetry(Path walPath, int dim) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        IOException last = null;
        while (System.nanoTime() < deadline) {
            try {
                return DurableFlatIndex.open(walPath, dim, DistanceFunction.EUCLIDEAN, false);
            } catch (IOException e) {
                last = e;
                Thread.sleep(20L);
            }
        }
        throw last != null ? last : new IOException("Timed out waiting for lock release: " + walPath);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
