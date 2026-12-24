package tech.pujit.strata.storage.segment;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.storage.manifest.StorageManifest;
import tech.pujit.strata.storage.manifest.StorageManifest.SegmentEntry;
import tech.pujit.strata.storage.segment.SealedSegment.Tombstone;
import tech.pujit.strata.storage.segment.SealedSegment.WriteResult;
import tech.pujit.strata.storage.wal.WalWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SegmentedDurableIndexTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Fresh open initializes gen-0 manifest and v2 WAL, supports add/overwrite/delete/search/reopen, and enforces closed lifecycle")
    void freshOpenMutationsReopenAndLifecycle() throws IOException {
        Path notes = tempDir.resolve("notes.txt");
        Files.writeString(notes, "preserve-me");

        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(tempDir, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(idx.dimension()).isEqualTo(2);
            assertThat(idx.size()).isZero();
            assertThat(idx.segmentCount()).isZero();
            assertThat(idx.checkpointLsn()).isZero();
            assertThat(idx.search(new float[]{0.0f, 0.0f}, 5)).isEmpty();

            idx.add(10L, new float[]{10.0f, 0.0f});
            idx.add(20L, new float[]{2.0f, 0.0f});
            idx.add(10L, new float[]{1.0f, 0.0f});
            assertThat(idx.delete(20L)).isTrue();
            assertThat(idx.delete(999L)).isFalse();
            idx.sync();

            assertThat(idx.size()).isEqualTo(1L);
            List<SearchResult> res = idx.search(new float[]{0.0f, 0.0f}, 5);
            assertThat(res).extracting(SearchResult::pointId).containsExactly(10L);
            assertThat(res.get(0).score()).isEqualTo(1.0f);
        }

        StorageManifest mf = StorageManifest.read(tempDir.resolve(StorageManifest.FILE_NAME));
        assertThat(mf.generation()).isZero();
        assertThat(mf.activeWalFile()).isEqualTo("wal-000001.log");
        assertThat(Files.readString(notes)).isEqualTo("preserve-me");

        try (SegmentedDurableIndex reopened = SegmentedDurableIndex.open(tempDir, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(reopened.size()).isEqualTo(1L);
            assertThat(reopened.search(new float[]{0.0f, 0.0f}, 5))
                .extracting(SearchResult::pointId).containsExactly(10L);
            reopened.add(30L, new float[]{0.5f, 0.0f});
            assertThat(reopened.search(new float[]{0.0f, 0.0f}, 2))
                .extracting(SearchResult::pointId).containsExactly(30L, 10L);
        }

        SegmentedDurableIndex closed = SegmentedDurableIndex.open(tempDir, 2, DistanceFunction.EUCLIDEAN, true, 0);
        closed.close();
        closed.close();
        assertThatThrownBy(() -> closed.size()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.dimension()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.segmentCount()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.checkpointLsn()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.openedReplayedRecords()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.sync()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.add(1L, new float[]{1.0f, 2.0f})).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.delete(1L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.search(new float[]{1.0f, 2.0f}, 1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("open() fails loudly on corrupt manifest, missing manifest, missing/corrupt segment, dup IDs, LSN order, and cleans orphans")
    void openValidationFailureModesAndPreSealedFastPathScan() throws IOException {
        Path badDir = tempDir.resolve("bad");
        Files.createDirectories(badDir);
        Files.write(badDir.resolve("wal-000001.log"), new byte[]{1, 2, 3});
        assertThatThrownBy(() -> SegmentedDurableIndex.open(badDir, 2, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Missing MANIFEST");

        Path d = tempDir.resolve("sealed");
        Files.createDirectories(d);
        WriteResult s1 = SealedSegment.write(d.resolve("seg-000001.seg"), 2, 1L, 3L, 2, sink -> {
            sink.accept(1L, new float[]{0.0f, 0.0f});
            sink.accept(2L, new float[]{5.0f, 0.0f});
        }, List.of());
        WriteResult s2 = SealedSegment.write(d.resolve("seg-000002.seg"), 2, 4L, 5L, 1, sink -> {
            sink.accept(1L, new float[]{10.0f, 0.0f});
        }, List.of());
        try (WalWriter w = WalWriter.openV2(d.resolve("wal-000002.log"), 6L, true)) {
            w.appendUpsert(3L, new float[]{2.0f, 0.0f});
        }
        Files.write(d.resolve("MANIFEST.tmp"), new byte[]{1, 2});
        SealedSegment.write(d.resolve("seg-000099.seg"), 2, 1L, 1L, 1, sink -> sink.accept(99L, new float[]{1f, 1f}), List.of());

        StorageManifest mf = new StorageManifest(
            2L, 5L,
            List.of(new SegmentEntry("seg-000001.seg", s1.fileSize(), s1.crc32()),
                    new SegmentEntry("seg-000002.seg", s2.fileSize(), s2.crc32())),
            "wal-000002.log", 6L
        );
        mf.writeAtomic(d);

        // Verify exact search across fast-path seg-000002 (live==entries), bitset-filtered seg-000001, and active index
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0);
             FlatIndex ref = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            ref.add(1L, new float[]{10.0f, 0.0f});
            ref.add(2L, new float[]{5.0f, 0.0f});
            ref.add(3L, new float[]{2.0f, 0.0f});
            assertThat(idx.segmentCount()).isEqualTo(2);
            assertThat(idx.checkpointLsn()).isEqualTo(5L);
            assertThat(idx.size()).isEqualTo(3L);
            assertThat(idx.search(new float[]{0.0f, 0.0f}, 3)).isEqualTo(ref.search(new float[]{0.0f, 0.0f}, 3));
            assertThat(Files.exists(d.resolve("MANIFEST.tmp"))).isFalse();
            assertThat(Files.exists(d.resolve("seg-000099.seg"))).isFalse();
        }

        // Duplicate pointId inside one segment fails loudly
        WriteResult dupSeg = SealedSegment.write(d.resolve("seg-000003.seg"), 2, 6L, 7L, 2, sink -> {
            sink.accept(77L, new float[]{1f, 1f});
            sink.accept(77L, new float[]{2f, 2f});
        }, List.of());
        WalWriter.openV2(d.resolve("wal-000003.log"), 8L, true).close();
        new StorageManifest(3L, 7L, List.of(
            new SegmentEntry("seg-000001.seg", s1.fileSize(), s1.crc32()),
            new SegmentEntry("seg-000002.seg", s2.fileSize(), s2.crc32()),
            new SegmentEntry("seg-000003.seg", dupSeg.fileSize(), dupSeg.crc32())
        ), "wal-000003.log", 8L).writeAtomic(d);
        assertThatThrownBy(() -> SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Duplicate pointId");

        // Non-increasing segment LSN fails loudly and releases Arena of seg-000001
        WriteResult badLsn = SealedSegment.write(d.resolve("seg-000004.seg"), 2, 2L, 4L, 1, sink -> {
            sink.accept(88L, new float[]{1f, 1f});
        }, List.of(new Tombstone(1L, 3L)));
        new StorageManifest(4L, 4L, List.of(
            new SegmentEntry("seg-000001.seg", s1.fileSize(), s1.crc32()),
            new SegmentEntry("seg-000004.seg", badLsn.fileSize(), badLsn.crc32())
        ), "wal-000003.log", 5L).writeAtomic(d);
        assertThatThrownBy(() -> SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("LSN");
        assertThat(Files.deleteIfExists(d.resolve("seg-000001.seg"))).isTrue();

        // Missing segment and corrupt manifest fail loudly
        assertThatThrownBy(() -> SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Missing sealed segment");

        Files.write(d.resolve("MANIFEST"), new byte[]{0, 1, 2});
        assertThatThrownBy(() -> SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("seal() handles empty no-op, tombstones, delete-readd, 3-segment shadowing, TRAP search, tombstone-only seal, and 25+ segments")
    void sealShadowingTrapTombstonesAndManySegments() throws IOException {
        Path d = tempDir.resolve("shadow");
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(idx.seal()).isFalse();
            idx.add(1L, new float[]{0.1f, 0.0f});
            idx.add(2L, new float[]{0.2f, 0.0f});
            idx.add(3L, new float[]{10.0f, 0.0f});
            idx.add(4L, new float[]{11.0f, 0.0f});
            assertThat(idx.seal()).isTrue();
            assertThat(idx.seal()).isFalse();

            // Shadow id=1 and delete id=2 so top-K TRAP hits seg-1's closest entries (0.1, 0.2)
            idx.add(1L, new float[]{5.0f, 0.0f});
            assertThat(idx.delete(2L)).isTrue();
            assertThat(idx.delete(9999L)).isFalse(); // unknown delete must not create tombstone-only churn
            // Active add-then-delete of sealed id=4 must NOT lose tombstone
            idx.add(4L, new float[]{20.0f, 0.0f});
            assertThat(idx.delete(4L)).isTrue();
            assertThat(idx.seal()).isTrue();

            // Verify fast-path + bitset top-K=2 returns live 1L and 3L cleanly (no truncated <2 result)
            assertThat(idx.search(new float[]{0.0f, 0.0f}, 2))
                .extracting(SearchResult::pointId).containsExactly(1L, 3L);

            // Delete-then-re-add in one active window across sealed id=3 -> stays live with new vector after reopen
            assertThat(idx.delete(3L)).isTrue();
            idx.add(3L, new float[]{0.5f, 0.0f});
            assertThat(idx.seal()).isTrue();
            // Same id across 3 segments: add 1L again -> active shadows all sealed slots of 1L
            idx.add(1L, new float[]{0.01f, 0.0f});
            assertThat(idx.seal()).isTrue();
        }

        try (SegmentedDurableIndex reopened = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(reopened.segmentCount()).isEqualTo(4);
            assertThat(reopened.size()).isEqualTo(2L);
            assertThat(reopened.search(new float[]{0.0f, 0.0f}, 5))
                .extracting(SearchResult::pointId).containsExactly(1L, 3L);
        }

        // Dimension mismatch on reopen fails loudly cleanly
        assertThatThrownBy(() -> SegmentedDurableIndex.open(d, 3, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class);

        // Tombstone-only seal (entryCount=0, tombstoneCount>0) -> reopen leaves all deleted
        try (SegmentedDurableIndex reopened = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(reopened.delete(1L)).isTrue();
            assertThat(reopened.delete(3L)).isTrue();
            assertThat(reopened.seal()).isTrue();
            assertThat(reopened.size()).isZero();
        }
        try (SegmentedDurableIndex afterEmpty = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(afterEmpty.segmentCount()).isEqualTo(5);
            assertThat(afterEmpty.size()).isZero();
            assertThat(afterEmpty.search(new float[]{0.0f, 0.0f}, 5)).isEmpty();
        }

        // Many small segments (25+) remain exact on reopen
        Path manyDir = tempDir.resolve("many");
        try (SegmentedDurableIndex many = SegmentedDurableIndex.open(manyDir, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            for (int i = 1; i <= 26; i++) {
                many.add(i, new float[]{i, 0.0f});
                assertThat(many.seal()).isTrue();
            }
        }
        try (SegmentedDurableIndex manyReopen = SegmentedDurableIndex.open(manyDir, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(manyReopen.segmentCount()).isEqualTo(26);
            assertThat(manyReopen.size()).isEqualTo(26L);
            assertThat(manyReopen.search(new float[]{0.0f, 0.0f}, 3))
                .extracting(SearchResult::pointId).containsExactly(1L, 2L, 3L);
        }
    }

    @Test
    @DisplayName("autoSealOps triggers automatic seals and resets counter on no-op seal")
    void autoSealOpsAndNoOpReset() throws IOException {
        Path d = tempDir.resolve("autoseal");
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, true, 3)) {
            idx.add(1L, new float[]{1f, 0f});
            idx.delete(1L);
            idx.add(2L, new float[]{2f, 0f});
            assertThat(idx.segmentCount()).isEqualTo(1);
            assertThat(idx.size()).isEqualTo(1L);

            // Unknown deletes trigger op count 3 with net empty active+pendingDeletes -> no-op resets counter
            idx.delete(800L);
            idx.delete(801L);
            idx.delete(802L);
            assertThat(idx.segmentCount()).isEqualTo(1);
            idx.add(3L, new float[]{3f, 0f});
            assertThat(idx.segmentCount()).isEqualTo(1); // counter reset cleanly at 3 above
        }
    }

    @Test
    @DisplayName("Seal failures pre-S5 and post-S5 fail-stop cleanly and recover Condition-2/orphan WALs on reopen")
    void sealFailStopPreAndPostS5AndOrphanWalRecovery() throws IOException {
        // Pre-S5 failure: directory occupying seg-000001.seg blocks move before manifest commit
        Path preDir = tempDir.resolve("pre-s5");
        SegmentedDurableIndex pre = SegmentedDurableIndex.open(preDir, 2, DistanceFunction.EUCLIDEAN, true, 0);
        pre.add(10L, new float[]{1f, 1f});
        Files.createDirectory(preDir.resolve("seg-000001.seg"));
        assertThatThrownBy(pre::seal).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> pre.add(11L, new float[]{2f, 2f})).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(pre::seal).isInstanceOf(IllegalStateException.class);
        Files.delete(preDir.resolve("seg-000001.seg"));
        try (SegmentedDurableIndex recovered = SegmentedDurableIndex.open(preDir, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(recovered.segmentCount()).isZero();
            assertThat(recovered.checkpointLsn()).isZero();
            assertThat(recovered.size()).isEqualTo(1L);
        }

        // Post-S5 failure: MANIFEST committed (ckpt=2), directory blocking wal-000002.log fails S6 -> Condition 2 recovery
        Path postDir = tempDir.resolve("post-s5");
        SegmentedDurableIndex post = SegmentedDurableIndex.open(postDir, 2, DistanceFunction.EUCLIDEAN, true, 0);
        post.add(10L, new float[]{1f, 0f});
        post.add(20L, new float[]{2f, 0f});
        Files.createDirectory(postDir.resolve("wal-000002.log"));
        assertThatThrownBy(post::seal).isInstanceOf(IOException.class);
        assertThatThrownBy(post::size).isInstanceOf(IllegalStateException.class);
        Files.delete(postDir.resolve("wal-000002.log"));

        // Orphan empty wal-000003.log under gen-1 manifest is cleaned alongside Condition-2 wal-000001.log
        WalWriter.openV2(postDir.resolve("wal-000003.log"), 99L, true).close();
        try (SegmentedDurableIndex recovered = SegmentedDurableIndex.open(postDir, 2, DistanceFunction.EUCLIDEAN, true, 0)) {
            assertThat(recovered.segmentCount()).isEqualTo(1);
            assertThat(recovered.checkpointLsn()).isEqualTo(2L);
            assertThat(recovered.size()).isEqualTo(2L);
            assertThat(Files.exists(postDir.resolve("wal-000001.log"))).isFalse();
            assertThat(Files.exists(postDir.resolve("wal-000003.log"))).isFalse();
            assertThat(Files.exists(postDir.resolve("wal-000002.log"))).isTrue();
        }

        // Orphan newer WAL containing uncommitted records fails loudly
        try (WalWriter w3 = WalWriter.openV2(postDir.resolve("wal-000003.log"), 3L, true)) {
            w3.appendUpsert(55L, new float[]{5f, 5f});
        }
        assertThatThrownBy(() -> SegmentedDurableIndex.open(postDir, 2, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Orphaned newer WAL");
    }

    @Test
    @DisplayName("Interleaved random add/overwrite/delete/seal/reopen matches direct FlatIndex across 3 metrics x 3 seeds")
    void interleavedRandomOpsParityAgainstFlatIndex() throws IOException {
        long[] seeds = {42L, 1337L, 2026L};
        int dim = 12;
        for (DistanceFunction metric : DistanceFunction.values()) {
            for (long seed : seeds) {
                Random rng = new Random(seed);
                Path runDir = tempDir.resolve("parity-" + metric.name() + "-" + seed);
                SegmentedDurableIndex dur = SegmentedDurableIndex.open(runDir, dim, metric, false, 0);
                try (FlatIndex ref = new FlatIndex(dim, metric)) {
                    for (int step = 0; step < 160; step++) {
                        int op = rng.nextInt(10);
                        long id = rng.nextInt(35);
                        if (op < 6) {
                            float[] v = randomVector(rng, dim);
                            dur.add(id, v);
                            ref.add(id, v);
                        } else if (op < 9) {
                            assertThat(dur.delete(id)).isEqualTo(ref.delete(id));
                        } else {
                            dur.seal();
                        }
                        if (step == 50 || step == 110) {
                            dur.close();
                            dur = SegmentedDurableIndex.open(runDir, dim, metric, false, 0);
                        }
                    }
                    dur.close();
                    dur = SegmentedDurableIndex.open(runDir, dim, metric, false, 0);
                    assertThat(dur.size()).isEqualTo(ref.size());
                    for (int q = 0; q < 8; q++) {
                        float[] query = randomVector(rng, dim);
                        List<SearchResult> actual = dur.search(query, 7);
                        List<SearchResult> expected = ref.search(query, 7);
                        assertThat(actual).hasSize(expected.size());
                        for (int r = 0; r < expected.size(); r++) {
                            float aScore = actual.get(r).score();
                            float eScore = expected.get(r).score();
                            assertThat(actual.get(r).pointId() == expected.get(r).pointId()
                                || withinRelTol(aScore, eScore)).isTrue();
                            assertThat(withinRelTol(aScore, eScore)).isTrue();
                        }
                    }
                } finally {
                    dur.close();
                }
            }
        }
    }

    @Test
    @DisplayName("Checkpointed reopen replays only post-seal WAL records (10 after 90-op seal, 0 immediately after seal)")
    void checkpointedReopenReportsExactReplayedRecordCount() throws IOException {
        Path d = tempDir.resolve("s1-replay-count");
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(idx.openedReplayedRecords()).isZero();
            for (int i = 1; i <= 90; i++) {
                idx.add(i, new float[]{i, 0.0f});
            }
            assertThat(idx.seal()).isTrue();
            for (int i = 91; i <= 100; i++) {
                idx.add(i, new float[]{i, 0.0f});
            }
        }
        try (SegmentedDurableIndex reopened = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(reopened.openedReplayedRecords()).isEqualTo(10L);
            assertThat(reopened.size()).isEqualTo(100L);
            assertThat(reopened.segmentCount()).isEqualTo(1);
            assertThat(reopened.checkpointLsn()).isEqualTo(90L);
            assertThat(reopened.seal()).isTrue();
        }
        try (SegmentedDurableIndex afterSeal = SegmentedDurableIndex.open(d, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(afterSeal.openedReplayedRecords()).isZero();
            assertThat(afterSeal.size()).isEqualTo(100L);
            assertThat(afterSeal.segmentCount()).isEqualTo(2);
            assertThat(afterSeal.checkpointLsn()).isEqualTo(100L);
        }
    }

    @Test
    @DisplayName("Unlisted orphan v2 WAL truncated at every byte 0..15 cleans up on open(), recovers pre-seal state, and supports subsequent add/reopen")
    void unlistedOrphanV2WalTruncatedEveryByteCleansUpAndRecovers() throws IOException {
        Path base = tempDir.resolve("orphan-v2-base");
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(base, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            idx.add(1L, new float[]{1.0f, 0.0f});
            idx.add(2L, new float[]{5.0f, 0.0f});
            assertThat(idx.seal()).isTrue();
        }
        Path hdrSrc = tempDir.resolve("hdr16.log");
        WalWriter.openV2(hdrSrc, 99L, false).close();
        byte[] hdr16 = Files.readAllBytes(hdrSrc);

        for (int len = 0; len < hdr16.length; len++) {
            Path sub = tempDir.resolve("orphan-v2-" + len);
            Files.createDirectories(sub);
            try (Stream<Path> s = Files.list(base)) {
                for (Path p : s.toList()) {
                    if (Files.isRegularFile(p)) {
                        Files.copy(p, sub.resolve(p.getFileName()));
                    }
                }
            }
            Path orphanWal = sub.resolve("wal-000009.log");
            Files.write(orphanWal, Arrays.copyOf(hdr16, len));

            try (SegmentedDurableIndex reopened = SegmentedDurableIndex.open(sub, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
                assertThat(Files.exists(orphanWal)).isFalse();
                assertThat(reopened.size()).isEqualTo(2L);
                assertThat(reopened.segmentCount()).isEqualTo(1);
                assertThat(reopened.search(new float[]{0.0f, 0.0f}, 2))
                    .extracting(SearchResult::pointId).containsExactly(1L, 2L);
                reopened.add(3L, new float[]{0.5f, 0.0f});
            }
            try (SegmentedDurableIndex afterAdd = SegmentedDurableIndex.open(sub, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
                assertThat(afterAdd.size()).isEqualTo(3L);
                assertThat(afterAdd.openedReplayedRecords()).isEqualTo(1L);
                assertThat(afterAdd.search(new float[]{0.0f, 0.0f}, 3))
                    .extracting(SearchResult::pointId).containsExactly(3L, 1L, 2L);
            }
        }
    }

    @Test
    @DisplayName("open() failure during orphan deletion closes attached WalWriter and releases FileLock (platform permitting)")
    void openFailureAfterWalAttachReleasesAttachedWalAndLock() throws IOException {
        Path probe = tempDir.resolve("delete-probe.tmp");
        Files.write(probe, new byte[]{1});
        boolean readOnlyBlocksDelete = false;
        if (probe.toFile().setReadOnly()) {
            try {
                Files.deleteIfExists(probe);
            } catch (IOException expected) {
                readOnlyBlocksDelete = true;
            }
        }
        if (Files.exists(probe)) {
            probe.toFile().setWritable(true);
            Files.deleteIfExists(probe);
        }
        Assumptions.assumeTrue(readOnlyBlocksDelete, "Platform allows deleting read-only files; P1 unlink-failure path skipped");

        Path dir = tempDir.resolve("p1-attach-leak");
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(dir, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            idx.add(1L, new float[]{1.0f, 0.0f});
        }
        Path orphan = dir.resolve("seg-000099.seg");
        Files.write(orphan, new byte[]{1, 2, 3});
        assertThat(orphan.toFile().setReadOnly()).isTrue();
        try {
            assertThatThrownBy(() -> SegmentedDurableIndex.open(dir, 2, DistanceFunction.EUCLIDEAN, false, 0))
                .isInstanceOf(IOException.class);
        } finally {
            assertThat(orphan.toFile().setWritable(true)).isTrue();
        }
        try (SegmentedDurableIndex recovered = SegmentedDurableIndex.open(dir, 2, DistanceFunction.EUCLIDEAN, false, 0)) {
            assertThat(Files.exists(orphan)).isFalse();
            assertThat(recovered.size()).isEqualTo(1L);
            assertThat(recovered.openedReplayedRecords()).isEqualTo(1L);
        }
    }

    private static boolean withinRelTol(float a, float b) {
        float scale = Math.max(1.0f, Math.max(Math.abs(a), Math.abs(b)));
        return Math.abs(a - b) <= 1e-5f * scale;
    }

    private static float[] randomVector(Random rng, int dim) {
        float[] v = new float[dim];
        for (int i = 0; i < dim; i++) {
            v[i] = rng.nextFloat() * 10.0f - 5.0f + 0.5f;
        }
        return v;
    }
}
