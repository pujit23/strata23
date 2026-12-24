package tech.pujit.strata.storage.segment;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.storage.manifest.StorageManifest;
import tech.pujit.strata.storage.wal.WalWriter;

import java.io.BufferedReader;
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

class SegmentCrashTest {

    @Test
    @DisplayName("S1/S2: commit-point table S0-S8 file reconstruction plus every-byte temp segment & temp manifest truncation")
    void testS1S2CommitPointTableAndEveryByteTempTruncations() throws IOException {
        long startNs = System.nanoTime();
        Path root = Files.createTempDirectory("strata-s2-");
        try {
            int dim = 4;
            float[] q = {1.0f, -1.0f, 0.5f, 0.25f};
            // Build golden baseline in goldDir: epoch 1 (ops 1..4) -> seal seg-1 -> epoch 2 (ops 5..8) -> seal seg-2 -> op 9
            Path epoch1Dir = root.resolve("epoch1");
            Path epoch2PreSealDir = root.resolve("epoch2-pre");
            Path epoch2PostSealDir = root.resolve("epoch2-post");
            Path epoch3Dir = root.resolve("epoch3");
            try (FlatIndex refBefore9 = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
                 FlatIndex refFull10 = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
                 FlatIndex refWith11 = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
                buildFixtureStages(epoch1Dir, epoch2PreSealDir, epoch2PostSealDir, epoch3Dir, dim, refBefore9, refFull10, refWith11);

                byte[] fullSeg2 = Files.readAllBytes(epoch2PostSealDir.resolve("seg-000002.seg"));
                byte[] fullMf2 = Files.readAllBytes(epoch2PostSealDir.resolve(StorageManifest.FILE_NAME));
                byte[] fullW2 = Files.readAllBytes(epoch3Dir.resolve("wal-000003.log"));

                // S0: Torn tail on active wal-000002.log drops incomplete last op (op 10)
                Path s0Dir = copyDir(epoch2PreSealDir, root.resolve("win-s0"));
                byte[] w1Bytes = Files.readAllBytes(s0Dir.resolve("wal-000002.log"));
                Files.write(s0Dir.resolve("wal-000002.log"), Arrays.copyOf(w1Bytes, w1Bytes.length - 4));
                assertRecoversExact(s0Dir, dim, q, refBefore9, 1);

                // S1 & S2->S3: EVERY byte offset truncation of seg-000002.seg.tmp (0..fullSeg2.length) with old MANIFEST + W1
                for (int len = 0; len <= fullSeg2.length; len++) {
                    Path caseDir = copyDir(epoch2PreSealDir, root.resolve("s1-seg-" + len));
                    try {
                        Files.write(caseDir.resolve("seg-000002.seg.tmp"), Arrays.copyOf(fullSeg2, len));
                        assertRecoversExact(caseDir, dim, q, refFull10, 1);
                        assertThat(Files.exists(caseDir.resolve("seg-000002.seg.tmp"))).isFalse();
                    } finally {
                        deleteRecursively(caseDir);
                    }
                }

                // S3->S4: Complete unlisted seg-000002.seg on disk while MANIFEST is still gen 1
                Path s3Dir = copyDir(epoch2PreSealDir, root.resolve("win-s3"));
                Files.write(s3Dir.resolve("seg-000002.seg"), fullSeg2);
                assertRecoversExact(s3Dir, dim, q, refFull10, 1);
                assertThat(Files.exists(s3Dir.resolve("seg-000002.seg"))).isFalse();

                // S4 & S4->S5: Unlisted seg-000002.seg + EVERY byte offset truncation of MANIFEST.tmp (0..fullMf2.length)
                for (int len = 0; len <= fullMf2.length; len++) {
                    Path caseDir = copyDir(epoch2PreSealDir, root.resolve("s4-mf-" + len));
                    try {
                        Files.write(caseDir.resolve("seg-000002.seg"), fullSeg2);
                        Files.write(caseDir.resolve("MANIFEST.tmp"), Arrays.copyOf(fullMf2, len));
                        assertRecoversExact(caseDir, dim, q, refFull10, 1);
                        assertThat(Files.exists(caseDir.resolve("MANIFEST.tmp"))).isFalse();
                        assertThat(Files.exists(caseDir.resolve("seg-000002.seg"))).isFalse();
                    } finally {
                        deleteRecursively(caseDir);
                    }
                }

                // S5->S6 (Condition 2): MANIFEST committed (gen 2), seg-000002 present, old W1 still present, W2 ABSENT
                Path s5Dir = copyDir(epoch2PostSealDir, root.resolve("win-s5-s6"));
                Files.delete(s5Dir.resolve("wal-000003.log"));
                Files.write(s5Dir.resolve("wal-000002.log"), w1Bytes);
                assertRecoversExact(s5Dir, dim, q, refFull10, 2);
                assertThat(Files.exists(s5Dir.resolve("wal-000002.log"))).isFalse();
                assertThat(Files.exists(s5Dir.resolve("wal-000003.log"))).isTrue();

                // S6: Old W1 still on disk + torn W2 header (0..15 B)
                for (int len = 0; len < WalWriter.HEADER_BYTES_V2; len++) {
                    Path caseDir = copyDir(epoch2PostSealDir, root.resolve("s6-w2-" + len));
                    try {
                        Files.write(caseDir.resolve("wal-000002.log"), w1Bytes);
                        Files.write(caseDir.resolve("wal-000003.log"), Arrays.copyOf(fullW2, len));
                        assertRecoversExact(caseDir, dim, q, refFull10, 2);
                        assertThat(Files.exists(caseDir.resolve("wal-000002.log"))).isFalse();
                    } finally {
                        deleteRecursively(caseDir);
                    }
                }

                // S6->S7: Valid empty W2 (16 B) + lingering old W1 on disk
                Path s67Dir = copyDir(epoch2PostSealDir, root.resolve("win-s6-s7"));
                Files.write(s67Dir.resolve("wal-000002.log"), w1Bytes);
                assertRecoversExact(s67Dir, dim, q, refFull10, 2);
                assertThat(Files.exists(s67Dir.resolve("wal-000002.log"))).isFalse();

                // S7: Committed gen 2 + empty W2 + old W1 already deleted
                Path s7Dir = copyDir(epoch2PostSealDir, root.resolve("win-s7"));
                assertRecoversExact(s7Dir, dim, q, refFull10, 2);

                // S7->S8: Committed gen 2 + W2 carrying new op 11
                Path s8Dir = copyDir(epoch3Dir, root.resolve("win-s8"));
                assertRecoversExact(s8Dir, dim, q, refWith11, 2);
            }
        } finally {
            deleteRecursively(root);
        }
        System.out.printf("[SEG-CRASH-TIME] S1_S2=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    @Test
    @DisplayName("S3: every-byte single-bit flips of segment and manifest fail loudly; missing/orphan/temp handled cleanly")
    void testS3BitFlipsMissingSegmentAndOrphans() throws IOException {
        long startNs = System.nanoTime();
        Path root = Files.createTempDirectory("strata-s3-");
        try {
            int dim = 4;
            Path base = root.resolve("base");
            try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(base, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
                idx.add(1L, new float[]{1f, 0f, 0f, 0f});
                idx.add(2L, new float[]{0f, 2f, 0f, 0f});
                assertThat(idx.seal()).isTrue();
                idx.add(3L, new float[]{0f, 0f, 3f, 0f});
            }

            byte[] segBytes = Files.readAllBytes(base.resolve("seg-000001.seg"));
            byte[] mfBytes = Files.readAllBytes(base.resolve(StorageManifest.FILE_NAME));

            // Every-byte single-bit flip of committed segment fails loudly
            for (int pos = 0; pos < segBytes.length; pos++) {
                Path d = copyDir(base, root.resolve("segflip-" + pos));
                try {
                    byte[] corrupted = segBytes.clone();
                    corrupted[pos] ^= 0x01;
                    Files.write(d.resolve("seg-000001.seg"), corrupted);
                    assertThatThrownBy(() -> SegmentedDurableIndex.open(d, dim, DistanceFunction.EUCLIDEAN, false, 0))
                        .isInstanceOf(IOException.class);
                } finally {
                    deleteRecursively(d);
                }
            }

            // Every-byte single-bit flip of MANIFEST fails loudly
            for (int pos = 0; pos < mfBytes.length; pos++) {
                Path d = copyDir(base, root.resolve("mfflip-" + pos));
                try {
                    byte[] corrupted = mfBytes.clone();
                    corrupted[pos] ^= 0x01;
                    Files.write(d.resolve(StorageManifest.FILE_NAME), corrupted);
                    assertThatThrownBy(() -> SegmentedDurableIndex.open(d, dim, DistanceFunction.EUCLIDEAN, false, 0))
                        .isInstanceOf(IOException.class);
                } finally {
                    deleteRecursively(d);
                }
            }

            // Missing listed segment fails loudly
            Path missing = copyDir(base, root.resolve("missing"));
            Files.delete(missing.resolve("seg-000001.seg"));
            assertThatThrownBy(() -> SegmentedDurableIndex.open(missing, dim, DistanceFunction.EUCLIDEAN, false, 0))
                .isInstanceOf(IOException.class);

            // Unlisted complete segment + leftover temp files cleaned automatically
            Path orphan = copyDir(base, root.resolve("orphan"));
            Files.write(orphan.resolve("seg-000002.seg"), segBytes);
            Files.write(orphan.resolve("MANIFEST.tmp"), new byte[]{1, 2, 3});
            Files.write(orphan.resolve("seg-000002.seg.tmp"), new byte[]{4, 5, 6});
            Files.write(orphan.resolve("wal-000009.log.tmp"), new byte[]{7, 8, 9});
            try (SegmentedDurableIndex recovered = SegmentedDurableIndex.open(orphan, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
                assertThat(recovered.size()).isEqualTo(3L);
                assertThat(recovered.segmentCount()).isEqualTo(1);
                assertThat(Files.exists(orphan.resolve("seg-000002.seg"))).isFalse();
                assertThat(Files.exists(orphan.resolve("MANIFEST.tmp"))).isFalse();
                assertThat(Files.exists(orphan.resolve("seg-000002.seg.tmp"))).isFalse();
                assertThat(Files.exists(orphan.resolve("wal-000009.log.tmp"))).isFalse();
            }
        } finally {
            deleteRecursively(root);
        }
        System.out.printf("[SEG-CRASH-TIME] S3=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    @Test
    @DisplayName("S4/S5: 3x3 random sequence parity with 3-segment shadowing & delete-readd, plus fast-path vs dead-bitset TRAP")
    void testS4ParityAndS5ShadowingTrap() throws IOException {
        long startNs = System.nanoTime();
        Path root = Files.createTempDirectory("strata-s4-s5-");
        try {
            // S4: 3 metrics x 3 seeds, interleaved add/upsert/delete/delete-readd/3-seg shadow/seals/reopens
            DistanceFunction[] funcs = {DistanceFunction.EUCLIDEAN, DistanceFunction.COSINE, DistanceFunction.DOT_PRODUCT};
            long[] seeds = {19L, 404L, 8080L};
            int dim = 16;
            for (DistanceFunction fn : funcs) {
                for (long seed : seeds) {
                    Random rng = new Random(seed);
                    Path dir = root.resolve("s4-" + fn + "-" + seed);
                    SegmentedDurableIndex dur = null;
                    try (FlatIndex direct = new FlatIndex(dim, fn)) {
                        dur = SegmentedDurableIndex.open(dir, dim, fn, false, 35);
                        for (int step = 1; step <= 240; step++) {
                            long id = step <= 3 ? 1L : rng.nextInt(45);
                            if (step <= 3 || step % 15 == 0) {
                                // Ensure same ID spans multiple segments and delete-then-readd triggers
                                float[] v = SegmentCrashChildMain.deterministicVector(dim, rng);
                                v[0] += 1.0f;
                                if (step % 30 == 0) {
                                    assertThat(dur.delete(id)).isEqualTo(direct.delete(id));
                                }
                                dur.add(id, v);
                                direct.add(id, v);
                            } else if (rng.nextInt(10) < 7) {
                                float[] v = SegmentCrashChildMain.deterministicVector(dim, rng);
                                v[0] += 1.0f;
                                dur.add(id, v);
                                direct.add(id, v);
                            } else {
                                assertThat(dur.delete(id)).isEqualTo(direct.delete(id));
                            }
                            if (step % 80 == 0) {
                                assertSearchEquivalent(dur.search(SegmentCrashChildMain.deterministicVector(dim, new Random(seed + step)), 8),
                                    direct.search(SegmentCrashChildMain.deterministicVector(dim, new Random(seed + step)), 8));
                                dur.close();
                                dur = SegmentedDurableIndex.open(dir, dim, fn, false, 35);
                            }
                        }
                        dur.seal();
                        dur.close();
                        dur = SegmentedDurableIndex.open(dir, dim, fn, false, 35);
                        assertThat(dur.size()).isEqualTo(direct.size());
                        for (int q = 0; q < 8; q++) {
                            float[] query = SegmentCrashChildMain.deterministicVector(dim, rng);
                            query[0] += 1.0f;
                            assertSearchEquivalent(dur.search(query, 10), direct.search(query, 10));
                        }
                    } finally {
                        if (dur != null) {
                            dur.close();
                        }
                    }
                }
            }

            // S5: TRAP stress — top 20 candidates in seg-1 shadowed/deleted across seg-2 (fast path active) & seg-3
            Path trapDir = root.resolve("s5-trap");
            float[] query = {0f, 0f, 0f, 0f};
            try (FlatIndex direct = new FlatIndex(4, DistanceFunction.EUCLIDEAN)) {
                SegmentedDurableIndex trap = SegmentedDurableIndex.open(trapDir, 4, DistanceFunction.EUCLIDEAN, false, 0);
                try {
                    for (int i = 1; i <= 30; i++) {
                        float[] v = {i, 0f, 0f, 0f};
                        trap.add(i, v);
                        direct.add(i, v);
                    }
                    assertThat(trap.seal()).isTrue(); // seg-1: entries 1..30 (distances 1..900)

                    // Without fast path bypassed on seg-1 (bitset active), put clean live entries in seg-2 (segLiveCount == entryCount fast path)
                    for (int i = 100; i < 110; i++) {
                        float[] v = {i, 0f, 0f, 0f};
                        trap.add(i, v);
                        direct.add(i, v);
                    }
                    assertThat(trap.seal()).isTrue(); // seg-2: untouched, fast path segLiveCount == entryCount!

                    // Delete 1..10 and shadow 11..20 with very large distances -> only 21..30 remain closest
                    for (int i = 1; i <= 10; i++) {
                        trap.delete(i);
                        direct.delete(i);
                    }
                    for (int i = 11; i <= 20; i++) {
                        float[] far = {1000f + i, 0f, 0f, 0f};
                        trap.add(i, far);
                        direct.add(i, far);
                    }
                    assertThat(trap.seal()).isTrue(); // seg-3: tombstones for 1..10 + shadowed 11..20 (fast path on seg-2 & seg-3!)
                    assertSearchEquivalent(trap.search(query, 5), direct.search(query, 5));
                    assertThat(trap.search(query, 5)).extracting(SearchResult::pointId).containsExactly(21L, 22L, 23L, 24L, 25L);
                } finally {
                    trap.close();
                }

                try (SegmentedDurableIndex reopened = SegmentedDurableIndex.open(trapDir, 4, DistanceFunction.EUCLIDEAN, false, 0)) {
                    assertSearchEquivalent(reopened.search(query, 5), direct.search(query, 5));
                    // Now kill every remaining entry in seg-1 & seg-2 leaving only clean fast-path seg-4
                    for (int i = 21; i <= 30; i++) {
                        reopened.delete(i);
                        direct.delete(i);
                    }
                    reopened.seal();
                    assertSearchEquivalent(reopened.search(query, 5), direct.search(query, 5));
                    assertThat(reopened.search(query, 5)).extracting(SearchResult::pointId).containsExactly(100L, 101L, 102L, 103L, 104L);
                }
            }
        } finally {
            deleteRecursively(root);
        }
        System.out.printf("[SEG-CRASH-TIME] S4_S5=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    @Test
    @DisplayName("S6/S7: child JVM kill with Process.destroyForcibly across autoSealOps boundaries and cross-JVM writer lock")
    void testS6ChildKillAndS7CrossJvmLock() throws Exception {
        long startNs = System.nanoTime();
        String cp = System.getProperty("java.class.path");
        String javaBin = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        Path root = Files.createTempDirectory("strata-s6-s7-");
        try {
            int dim = 8;
            int autoSealOps = 12;
            int[] ackTargets = {7, 12, 24, 36, 55};
            for (int r = 0; r < ackTargets.length; r++) {
                int targetAck = ackTargets[r];
                Path dir = root.resolve("kill-" + r);
                Process proc = new ProcessBuilder(
                    javaBin,
                    "--add-modules", "jdk.incubator.vector",
                    "--enable-native-access=ALL-UNNAMED",
                    "-cp", cp,
                    SegmentCrashChildMain.class.getName(),
                    dir.toString(),
                    Integer.toString(dim),
                    Integer.toString(autoSealOps),
                    "2",
                    "2000"
                ).redirectErrorStream(true).start();

                List<Long> acked = new ArrayList<>();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("ACK:")) {
                            acked.add(Long.parseLong(line.substring(4)));
                            if (acked.size() >= targetAck) {
                                proc.destroyForcibly();
                                break;
                            }
                        }
                    }
                    proc.waitFor(5, TimeUnit.SECONDS);
                    while (reader.ready() && (line = reader.readLine()) != null) {
                        if (line.startsWith("ACK:")) {
                            acked.add(Long.parseLong(line.substring(4)));
                        }
                    }
                } finally {
                    if (proc.isAlive()) {
                        proc.destroyForcibly();
                        proc.waitFor(5, TimeUnit.SECONDS);
                    }
                }
                assertThat(acked).hasSizeGreaterThanOrEqualTo(targetAck);
                long maxAck = acked.get(acked.size() - 1);

                try (SegmentedDurableIndex recovered = openWithLockRetry(dir, dim, autoSealOps);
                     FlatIndex exactAtAck = replayChildSteps(dim, maxAck);
                     FlatIndex exactPlusOne = replayChildSteps(dim, maxAck + 1L)) {
                    long recSize = recovered.size();
                    assertThat(recSize).isIn(exactAtAck.size(), exactPlusOne.size());
                    float[] query = new float[dim];
                    List<SearchResult> actual = recovered.search(query, 20);
                    boolean matchesAck = actual.equals(exactAtAck.search(query, 20));
                    boolean matchesPlusOne = actual.equals(exactPlusOne.search(query, 20));
                    assertThat(matchesAck || matchesPlusOne).isTrue();
                    if (maxAck >= autoSealOps) {
                        assertThat(recovered.segmentCount()).isGreaterThanOrEqualTo(1);
                    }
                    // Continue writing and sealing after recovery
                    recovered.add(99_999L, new float[dim]);
                    assertThat(recovered.seal()).isTrue();
                }
            }

            // S7 cross-JVM lock
            Path lockDir = root.resolve("cross-lock");
            Process holder = new ProcessBuilder(
                javaBin,
                "--add-modules", "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
                "-cp", cp,
                SegmentCrashChildMain.class.getName(),
                lockDir.toString(),
                "4",
                "10",
                "25",
                "500"
            ).redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                boolean ready = false;
                while ((line = reader.readLine()) != null) {
                    if ("READY".equals(line)) {
                        ready = true;
                        break;
                    }
                }
                assertThat(ready).isTrue();
                assertThatThrownBy(() -> SegmentedDurableIndex.open(lockDir, 4, DistanceFunction.EUCLIDEAN, false, 10))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("locked");
            } finally {
                holder.destroyForcibly();
                holder.waitFor(5, TimeUnit.SECONDS);
            }
            try (SegmentedDurableIndex acquired = openWithLockRetry(lockDir, 4, 10)) {
                assertThat(acquired.dimension()).isEqualTo(4);
            }
        } finally {
            deleteRecursively(root);
        }
        System.out.printf("[SEG-CRASH-TIME] S6_S7=%.3fs%n", (System.nanoTime() - startNs) / 1e9);
    }

    private static void buildFixtureStages(
        Path epoch1Dir, Path epoch2PreSealDir, Path epoch2PostSealDir, Path epoch3Dir, int dim,
        FlatIndex refBefore9, FlatIndex refFull10, FlatIndex refWith11
    ) throws IOException {
        Random rng = new Random(2026L);
        float[][] vecs = new float[8][];
        for (int i = 0; i < vecs.length; i++) {
            vecs[i] = SegmentCrashChildMain.deterministicVector(dim, rng);
        }
        // Ops 1..4 -> seal seg-1
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(epoch1Dir, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
            applyOp(idx, refBefore9, refFull10, refWith11, 1L, vecs[0], true, true, true);
            applyOp(idx, refBefore9, refFull10, refWith11, 2L, vecs[1], true, true, true);
            applyOp(idx, refBefore9, refFull10, refWith11, 3L, vecs[2], true, true, true);
            applyOp(idx, refBefore9, refFull10, refWith11, 4L, vecs[3], true, true, true);
            assertThat(idx.seal()).isTrue();
        }
        copyDir(epoch1Dir, epoch2PreSealDir);
        // Ops 5..8 -> active WAL epoch 2 (op 8 deleted for pre-last snapshot vs op 8 present)
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(epoch2PreSealDir, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
            applyOp(idx, refBefore9, refFull10, refWith11, 2L, null, true, true, true); // delete sealed id 2
            applyOp(idx, refBefore9, refFull10, refWith11, 3L, vecs[4], true, true, true); // shadow sealed id 3
            applyOp(idx, refBefore9, refFull10, refWith11, 5L, vecs[5], true, true, true);
            applyOp(idx, refBefore9, refFull10, refWith11, 6L, vecs[6], false, true, true); // op 8 omitted in refBefore9
        }
        copyDir(epoch2PreSealDir, epoch2PostSealDir);
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(epoch2PostSealDir, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(idx.seal()).isTrue();
        }
        copyDir(epoch2PostSealDir, epoch3Dir);
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(epoch3Dir, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
            applyOp(idx, refBefore9, refFull10, refWith11, 7L, vecs[7], false, false, true);
        }
    }

    private static void applyOp(
        SegmentedDurableIndex idx, FlatIndex a, FlatIndex b, FlatIndex c, long id, float[] vec,
        boolean inA, boolean inB, boolean inC
    ) {
        if (vec != null) {
            idx.add(id, vec);
            if (inA) {
                a.add(id, vec);
            }
            if (inB) {
                b.add(id, vec);
            }
            if (inC) {
                c.add(id, vec);
            }
        } else {
            idx.delete(id);
            if (inA) {
                a.delete(id);
            }
            if (inB) {
                b.delete(id);
            }
            if (inC) {
                c.delete(id);
            }
        }
    }

    private static void assertRecoversExact(Path dir, int dim, float[] query, FlatIndex expected, int expectedSegs) throws IOException {
        try (SegmentedDurableIndex recovered = SegmentedDurableIndex.open(dir, dim, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(recovered.segmentCount()).isEqualTo(expectedSegs);
            assertThat(recovered.size()).isEqualTo(expected.size());
            assertSearchEquivalent(recovered.search(query, 10), expected.search(query, 10));
        }
    }

    private static FlatIndex replayChildSteps(int dim, long count) {
        FlatIndex ref = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
        Random rng = new Random(90210L);
        for (long step = 1; step <= count; step++) {
            long pointId = step % 19;
            if (step % 5 != 0) {
                ref.add(pointId, SegmentCrashChildMain.deterministicVector(dim, rng));
            } else {
                ref.delete(pointId);
            }
        }
        return ref;
    }

    private static SegmentedDurableIndex openWithLockRetry(Path dir, int dim, int autoSealOps) throws IOException {
        IOException last = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            try {
                return SegmentedDurableIndex.open(dir, dim, DistanceFunction.EUCLIDEAN, false, autoSealOps);
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last != null ? last : new IOException("Timed out waiting for lock release: " + dir);
    }

    private static void assertSearchEquivalent(List<SearchResult> actual, List<SearchResult> expected) {
        assertThat(actual).hasSize(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            SearchResult a = actual.get(i);
            SearchResult e = expected.get(i);
            float scale = Math.max(1.0f, Math.max(Math.abs(a.score()), Math.abs(e.score())));
            float tol = 1e-5f * scale;
            assertThat(Math.abs(a.score() - e.score())).isLessThanOrEqualTo(tol);
            assertThat(a.pointId()).isEqualTo(e.pointId());
        }
    }

    private static Path copyDir(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        try (Stream<Path> s = Files.list(src)) {
            for (Path p : s.toList()) {
                if (Files.isRegularFile(p)) {
                    Files.copy(p, dst.resolve(p.getFileName()));
                }
            }
        }
        return dst;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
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
