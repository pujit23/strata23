package tech.pujit.strata.storage.wal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WalRecoveryDurableIndexTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Recovery replays logs, truncates torn header/tail with force, removes stale bytes, and continues gapless LSNs")
    void testRecoveryTruncatesTornTailAndRemovesStaleBytes() throws IOException {
        Path emptyPath = tempDir.resolve("empty.wal");
        Files.createFile(emptyPath);
        try (FlatIndex target = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            WalRecovery.RecoveryResult r = WalRecovery.recover(emptyPath, target);
            assertThat(r).isEqualTo(new WalRecovery.RecoveryResult(0L, 0L, 0, false));
        }

        // Torn header (4 bytes matching prefix) truncates to 0 B
        Path tornHdrPath = tempDir.resolve("torn-hdr.wal");
        Files.write(tornHdrPath, new byte[]{'S', 'T', 'R', 'A'});
        try (FlatIndex target = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            WalRecovery.RecoveryResult r = WalRecovery.recover(tornHdrPath, target);
            assertThat(r).isEqualTo(new WalRecovery.RecoveryResult(0L, 0L, 0, true));
            assertThat(Files.size(tornHdrPath)).isEqualTo(0L);
        }

        // Write 3 records, cut mid-record 3, recover, append new records, recover again with exact byte size
        Path walPath = tempDir.resolve("tail.wal");
        try (DurableFlatIndex idx = DurableFlatIndex.open(walPath, 2, DistanceFunction.EUCLIDEAN)) {
            idx.add(10L, new float[]{1.0f, 0.0f});
            idx.add(20L, new float[]{0.0f, 1.0f});
            idx.add(30L, new float[]{5.0f, 5.0f});
        }
        long expectedPrefixBytes = 8L + (29L + 8L) * 2L;
        long fullBytes = Files.size(walPath);
        byte[] prefixWithTornTail = java.util.Arrays.copyOf(Files.readAllBytes(walPath), (int) (fullBytes - 7));
        Files.write(walPath, prefixWithTornTail);

        try (DurableFlatIndex reopened = DurableFlatIndex.open(walPath, 2, DistanceFunction.EUCLIDEAN)) {
            assertThat(reopened.size()).isEqualTo(2L);
            assertThat(reopened.nextLsn()).isEqualTo(3L);
            // File was truncated and forced before attachRecovered
            assertThat(Files.size(walPath)).isEqualTo(expectedPrefixBytes);
            reopened.add(40L, new float[]{0.1f, 0.1f});
            assertThat(reopened.nextLsn()).isEqualTo(4L);
        }

        long expectedFinalBytes = expectedPrefixBytes + (29L + 8L);
        assertThat(Files.size(walPath)).isEqualTo(expectedFinalBytes);

        try (DurableFlatIndex third = DurableFlatIndex.open(walPath, 2, DistanceFunction.EUCLIDEAN)) {
            assertThat(third.size()).isEqualTo(3L);
            assertThat(third.nextLsn()).isEqualTo(4L);
            assertThat(Files.size(walPath)).isEqualTo(expectedFinalBytes);
            List<SearchResult> top = third.search(new float[]{0.0f, 0.0f}, 3);
            assertThat(top).extracting(SearchResult::pointId).containsExactly(40L, 10L, 20L);
        }
    }

    @Test
    @DisplayName("Second channel behavior while writer holds lock is recorded, and recovery fails loudly on mid-log corruption or dim mismatch")
    void testSecondChannelBehaviorAndLoudCorruption() throws IOException {
        Path lockedPath = tempDir.resolve("locked.wal");
        try (DurableFlatIndex writer = DurableFlatIndex.open(lockedPath, 2, DistanceFunction.EUCLIDEAN)) {
            writer.add(1L, new float[]{1.0f, 2.0f});
            // Verify opening a second writer fails
            assertThatThrownBy(() -> DurableFlatIndex.open(lockedPath, 2, DistanceFunction.EUCLIDEAN))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("locked");
            // Open a second read-only channel directly and record platform locking behavior
            try (FileChannel secondRead = FileChannel.open(lockedPath, StandardOpenOption.READ)) {
                ByteBuffer probe = ByteBuffer.allocate(32);
                String behavior;
                try {
                    secondRead.read(probe, 0L);
                    behavior = "read-allowed";
                } catch (IOException e) {
                    behavior = "read-blocked: " + e.getClass().getSimpleName();
                }
                System.out.println("[WAL-LOCK-READ] " + behavior);
                assertThat(behavior).isNotBlank();
            }
        }

        // Dimension mismatch & mid-log corruption fail loudly without truncating
        try (DurableFlatIndex idx = DurableFlatIndex.open(lockedPath, 2, DistanceFunction.EUCLIDEAN)) {
            idx.add(2L, new float[]{3.0f, 4.0f});
        }
        assertThatThrownBy(() -> DurableFlatIndex.open(lockedPath, 4, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("dimension");

        byte[] raw = Files.readAllBytes(lockedPath);
        raw[16] ^= 0x01;
        Files.write(lockedPath, raw);
        assertThatThrownBy(() -> DurableFlatIndex.open(lockedPath, 2, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Mid-log corruption");
    }

    @Test
    @DisplayName("DurableFlatIndex validates before logging, logs missing delete (Option B), fail-stops if apply throws, and enforces lifecycle")
    void testDurableIndexLifecycleValidationOptionBDeleteAndApplyFailStop() throws IOException {
        Path tooLargeDim = tempDir.resolve("bad-dim.wal");
        assertThatThrownBy(() -> DurableFlatIndex.open(null, 2, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DurableFlatIndex.open(tooLargeDim, 0, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DurableFlatIndex.open(tooLargeDim, WalWriter.MAX_DIM + 1, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DurableFlatIndex.open(tooLargeDim, 2, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(tooLargeDim)).isFalse();

        Path walPath = tempDir.resolve("lifecycle.wal");
        DurableFlatIndex idx = DurableFlatIndex.open(walPath, 2, DistanceFunction.EUCLIDEAN, false);
        try (idx) {
            // Validation errors do not touch WAL or LSN
            assertThatThrownBy(() -> idx.add(1L, null)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> idx.add(1L, new float[]{1.0f})).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> idx.add(1L, new float[]{Float.NaN, 0.0f})).isInstanceOf(IllegalArgumentException.class);
            assertThat(idx.nextLsn()).isEqualTo(1L);

            // Option B delete of missing ID still logs DELETE (LSN advances) and returns false
            assertThat(idx.delete(999L)).isFalse();
            assertThat(idx.nextLsn()).isEqualTo(2L);
            assertThatThrownBy(() -> idx.search(new float[]{0.0f, 0.0f}, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThat(idx.isFailed()).isFalse(); // validation errors on search do not trip fail-stop

            idx.add(5L, new float[]{1.0f, 1.0f});
            idx.sync();
            assertThat(idx.delete(5L)).isTrue();
            idx.add(5L, new float[]{0.0f, 0.0f}); // delete then re-add
            idx.sync();
            assertThat(idx.nextLsn()).isEqualTo(5L);
        }
        idx.close(); // idempotent after try-with-resources close
        assertThatThrownBy(idx::size).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(idx::dimension).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> idx.add(1L, new float[]{0.0f, 0.0f})).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> idx.delete(1L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> idx.search(new float[]{0.0f, 0.0f}, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(idx::sync).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(idx::nextLsn).isInstanceOf(IllegalStateException.class);

        // Reopen confirms delete-then-re-add + Option B missing delete replay cleanly
        try (DurableFlatIndex reopened = DurableFlatIndex.open(walPath, 2, DistanceFunction.EUCLIDEAN)) {
            assertThat(reopened.size()).isEqualTo(1L);
            assertThat(reopened.nextLsn()).isEqualTo(5L);
            assertThat(reopened.search(new float[]{0.0f, 0.0f}, 1)).containsExactly(new SearchResult(5L, 0.0f));
        }

        // Fail-stop when applying a logged delete to FlatIndex throws
        Path delFailPath = tempDir.resolve("delete-fail.wal");
        FlatIndex throwingDelete = new FlatIndex(2, DistanceFunction.EUCLIDEAN) {
            @Override
            public boolean delete(long pointId) {
                throw new RuntimeException("simulated index delete failure");
            }
        };
        DurableFlatIndex failingDel = new DurableFlatIndex(throwingDelete, new WalWriter(delFailPath, true));
        failingDel.add(7L, new float[]{1.0f, 2.0f});
        assertThatThrownBy(() -> failingDel.delete(7L))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("simulated index delete failure");
        assertThat(failingDel.isFailed()).isTrue();
        assertThatThrownBy(() -> failingDel.add(8L, new float[]{1.0f, 2.0f}))
            .isInstanceOf(IllegalStateException.class);
        try (DurableFlatIndex recoveredAfterDelFail = DurableFlatIndex.open(delFailPath, 2, DistanceFunction.EUCLIDEAN)) {
            assertThat(recoveredAfterDelFail.size()).isEqualTo(0L);
            assertThat(recoveredAfterDelFail.nextLsn()).isEqualTo(3L);
        }

        // Fail-stop when applying a logged mutation to FlatIndex throws
        Path applyFailPath = tempDir.resolve("apply-fail.wal");
        FlatIndex throwingIndex = new FlatIndex(2, DistanceFunction.EUCLIDEAN) {
            @Override
            public void add(long pointId, float[] vector) {
                throw new RuntimeException("simulated index apply failure");
            }
        };
        WalWriter writer = new WalWriter(applyFailPath, true);
        DurableFlatIndex failing = new DurableFlatIndex(throwingIndex, writer);
        assertThatThrownBy(() -> failing.add(42L, new float[]{2.0f, 3.0f}))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("simulated index apply failure");
        assertThat(failing.isFailed()).isTrue();
        assertThatThrownBy(() -> failing.delete(42L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> failing.search(new float[]{0.0f, 0.0f}, 1)).isInstanceOf(IllegalStateException.class);

        // Because WAL was logged before apply threw, reopening recovers point 42 cleanly
        try (DurableFlatIndex recovered = DurableFlatIndex.open(applyFailPath, 2, DistanceFunction.EUCLIDEAN)) {
            assertThat(recovered.size()).isEqualTo(1L);
            assertThat(recovered.search(new float[]{2.0f, 3.0f}, 1)).containsExactly(new SearchResult(42L, 0.0f));
        }
    }

    @Test
    @DisplayName("C3 equivalence: recovered DurableFlatIndex matches direct FlatIndex across multiple seeds")
    void testEquivalenceAgainstDirectFlatIndexMultipleSeeds() throws IOException {
        long[] seeds = new long[]{11L, 77L, 2026L};
        int dim = 16;
        for (long seed : seeds) {
            Random rng = new Random(seed);
            Path walPath = tempDir.resolve("c3-" + seed + ".wal");
            try (FlatIndex direct = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
                DurableFlatIndex durable = DurableFlatIndex.open(walPath, dim, DistanceFunction.EUCLIDEAN, false);
                try {
                    for (int step = 0; step < 120; step++) {
                        long id = rng.nextInt(40);
                        if (rng.nextInt(10) < 7) {
                            float[] vec = randomVec(rng, dim);
                            direct.add(id, vec);
                            durable.add(id, vec);
                        } else {
                            boolean expectedDel = direct.delete(id);
                            boolean actualDel = durable.delete(id);
                            assertThat(actualDel).isEqualTo(expectedDel);
                        }
                        if (step == 60) {
                            durable.close();
                            durable = DurableFlatIndex.open(walPath, dim, DistanceFunction.EUCLIDEAN, false);
                        }
                    }
                    durable.close();
                } finally {
                    durable.close();
                }

                try (DurableFlatIndex recovered = DurableFlatIndex.open(walPath, dim, DistanceFunction.EUCLIDEAN)) {
                    assertThat(recovered.size()).isEqualTo(direct.size());
                    assertThat(recovered.nextLsn()).isEqualTo(121L);
                    for (int q = 0; q < 10; q++) {
                        float[] query = randomVec(rng, dim);
                        assertThat(recovered.search(query, 10)).isEqualTo(direct.search(query, 10));
                    }
                }
            }
        }
    }

    private static float[] randomVec(Random rng, int dim) {
        float[] v = new float[dim];
        for (int i = 0; i < dim; i++) {
            v[i] = rng.nextFloat() * 20.0f - 10.0f;
        }
        return v;
    }
}
