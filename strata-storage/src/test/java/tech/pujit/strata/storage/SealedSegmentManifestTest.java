package tech.pujit.strata.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.pujit.strata.storage.manifest.StorageManifest;
import tech.pujit.strata.storage.manifest.StorageManifest.SegmentEntry;
import tech.pujit.strata.storage.segment.SealedSegment;
import tech.pujit.strata.storage.segment.SealedSegment.Tombstone;
import tech.pujit.strata.storage.segment.SealedSegment.WriteResult;
import tech.pujit.strata.storage.wal.WalWriter;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SealedSegmentManifestTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("SealedSegment round-trips odd-aligned vectors, point IDs, tombstones, and independent CRC32")
    void sealedSegmentRoundTripOddAlignmentAndCrc() throws IOException {
        Path segPath = tempDir.resolve("seg-000001.seg");
        long[] ids = {101L, 202L, 303L};
        float[][] vecs = {
            {1.0f, -2.5f, 3.25f},
            {4.5f, 5.0f, -6.75f},
            {7.25f, -8.0f, 9.5f}
        };
        List<Tombstone> tombstones = List.of(new Tombstone(77L, 6L), new Tombstone(88L, 12L));

        WriteResult written = SealedSegment.write(
            segPath,
            3,
            5L,
            12L,
            3,
            sink -> {
                for (int i = 0; i < ids.length; i++) {
                    sink.accept(ids[i], vecs[i]);
                }
            },
            tombstones
        );

        long expectedSize = 64L + (3L * 3 * 4) + (3L * 8) + (2L * 16) + 4L;
        assertThat(written.fileSize()).isEqualTo(expectedSize);
        assertThat(Files.exists(tempDir.resolve("seg-000001.seg.tmp"))).isFalse();

        byte[] raw = Files.readAllBytes(segPath);
        assertThat(raw.length).isEqualTo((int) expectedSize);
        ByteBuffer le = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(le.getInt(0)).isEqualTo(0x47455353);
        assertThat(le.getInt(4)).isEqualTo(1);
        assertThat(le.getInt(8)).isEqualTo(0);
        assertThat(le.getInt(12)).isEqualTo(3);
        assertThat(le.getInt(16)).isEqualTo(3);
        assertThat(le.getInt(20)).isEqualTo(2);
        assertThat(le.getLong(24)).isEqualTo(5L);
        assertThat(le.getLong(32)).isEqualTo(12L);
        for (int i = 40; i < 64; i++) {
            assertThat(raw[i]).isZero();
        }
        assertThat(crc32(raw, 0, raw.length - 4)).isEqualTo(written.crc32());
        assertThat(le.getInt(raw.length - 4)).isEqualTo(written.crc32());

        try (SealedSegment seg = SealedSegment.openAndVerify(segPath, 3, written.fileSize(), written.crc32())) {
            assertThat(seg.dimension()).isEqualTo(3);
            assertThat(seg.entryCount()).isEqualTo(3);
            assertThat(seg.tombstoneCount()).isEqualTo(2);
            assertThat(seg.minLsn()).isEqualTo(5L);
            assertThat(seg.maxLsn()).isEqualTo(12L);
            assertThat(seg.fileSize()).isEqualTo(expectedSize);
            MemorySegment mapped = seg.mappedVectors();
            ValueLayout.OfFloat floatLe = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 3; i++) {
                assertThat(seg.pointIdAt(i)).isEqualTo(ids[i]);
                long off = seg.vectorOffsetBytes(i);
                for (int d = 0; d < 3; d++) {
                    assertThat(mapped.get(floatLe, off + (long) d * Float.BYTES)).isEqualTo(vecs[i][d]);
                }
            }
            assertThat(seg.tombstoneAt(0)).isEqualTo(new Tombstone(77L, 6L));
            assertThat(seg.tombstoneAt(1)).isEqualTo(new Tombstone(88L, 12L));
            assertThatThrownBy(() -> seg.vectorOffsetBytes(-1)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> seg.pointIdAt(3)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> seg.tombstoneAt(2)).isInstanceOf(IndexOutOfBoundsException.class);
        }

        SealedSegment seg2 = SealedSegment.openAndVerify(segPath, 3, written.fileSize(), written.crc32());
        seg2.close();
        seg2.close();
        assertThat(Files.deleteIfExists(segPath)).isTrue();
    }

    @Test
    @DisplayName("SealedSegment supports tombstone-only segments and rejects invalid writes cleanly")
    void sealedSegmentTombstoneOnlyAndValidation() throws IOException {
        Path segPath = tempDir.resolve("seg-000002.seg");
        List<Tombstone> tombs = List.of(new Tombstone(9L, 10L), new Tombstone(15L, 11L));
        WriteResult res = SealedSegment.write(segPath, 4, 10L, 11L, 0, sink -> {}, tombs);
        assertThat(res.fileSize()).isEqualTo(64L + 32L + 4L);

        try (SealedSegment seg = SealedSegment.openAndVerify(segPath, 4, res.fileSize(), res.crc32())) {
            assertThat(seg.entryCount()).isZero();
            assertThat(seg.tombstoneCount()).isEqualTo(2);
            assertThat(seg.tombstoneAt(0)).isEqualTo(new Tombstone(9L, 10L));
            assertThat(seg.tombstoneAt(1)).isEqualTo(new Tombstone(15L, 11L));
        }

        Path bad = tempDir.resolve("seg-000003.seg");
        assertThatThrownBy(() -> SealedSegment.write(bad, 4, 1L, 1L, 0, sink -> {}, List.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SealedSegment.write(bad, 2, 1L, 1L, 1,
            sink -> sink.accept(1L, new float[]{1.0f, Float.NaN}), List.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SealedSegment.write(bad, 2, 5L, 4L, 1,
            sink -> sink.accept(1L, new float[]{1.0f, 2.0f}), List.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SealedSegment.write(bad, 2, 2L, 5L, 1,
            sink -> sink.accept(1L, new float[]{1.0f, 2.0f}), List.of(new Tombstone(2L, 6L))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(tempDir.resolve("seg-000003.seg.tmp"))).isFalse();
    }

    @Test
    @DisplayName("SealedSegment fails with IOException on every-byte truncation, every-byte flip, and invalid headers")
    void sealedSegmentTruncationAndCorruptionFailWithIOException() throws IOException {
        Path segPath = tempDir.resolve("seg-000001.seg");
        WriteResult res = SealedSegment.write(
            segPath,
            4,
            1L,
            5L,
            2,
            sink -> {
                sink.accept(10L, new float[]{1f, 2f, 3f, 4f});
                sink.accept(20L, new float[]{5f, 6f, 7f, 8f});
            },
            List.of(new Tombstone(30L, 4L))
        );
        byte[] good = Files.readAllBytes(segPath);

        for (int len = 0; len < good.length; len++) {
            long truncLen = len;
            Path p = tempDir.resolve("trunc-" + len + ".seg");
            byte[] slice = new byte[len];
            System.arraycopy(good, 0, slice, 0, len);
            Files.write(p, slice);
            assertThrows(IOException.class, () -> SealedSegment.openAndVerify(p, 4, truncLen, res.crc32()),
                "Expected IOException at truncation len=" + len);
            Files.deleteIfExists(p);
        }

        for (int pos = 0; pos < good.length; pos++) {
            byte[] flipped = good.clone();
            flipped[pos] ^= 0x01;
            Path p = tempDir.resolve("flip-" + pos + ".seg");
            Files.write(p, flipped);
            assertThrows(IOException.class, () -> SealedSegment.openAndVerify(p, 4, good.length, res.crc32()),
                "Expected IOException at bit flip pos=" + pos);
            Files.deleteIfExists(p);
        }

        byte[] badFlags = good.clone();
        ByteBuffer.wrap(badFlags).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 1);
        assertInvalidSegmentWithValidCrc(badFlags, 4);

        byte[] badReserved = good.clone();
        badReserved[45] = 7;
        assertInvalidSegmentWithValidCrc(badReserved, 4);

        byte[] badTombLsn = good.clone();
        ByteBuffer.wrap(badTombLsn).order(ByteOrder.LITTLE_ENDIAN).putLong(64 + 32 + 16 + 8, 99L);
        assertInvalidSegmentWithValidCrc(badTombLsn, 4);

        assertThrows(IOException.class, () -> SealedSegment.openAndVerify(segPath, 5, res.fileSize(), res.crc32()));
        assertThrows(IOException.class, () -> SealedSegment.openAndVerify(segPath, 4, res.fileSize() + 1L, res.crc32()));
        assertThrows(IOException.class, () -> SealedSegment.openAndVerify(segPath, 4, res.fileSize(), res.crc32() ^ 1));
        assertThatThrownBy(() -> SealedSegment.openAndVerify(segPath, 0, res.fileSize(), res.crc32()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("StorageManifest round-trips atomically and validates fixed segment and WAL filename patterns")
    void manifestRoundTripAndPatternValidation() throws IOException {
        StorageManifest m1 = new StorageManifest(
            3L,
            42L,
            List.of(new SegmentEntry("seg-000001.seg", 128L, 111), new SegmentEntry("seg-000002.seg", 256L, 222)),
            "wal-000003.log",
            43L
        );
        byte[] encoded = m1.encode();
        ByteBuffer le = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(le.getInt(0)).isEqualTo(0x464E414D);
        assertThat(le.getInt(4)).isEqualTo(1);
        assertThat(le.getInt(8)).isEqualTo(0);
        assertThat(le.getInt(encoded.length - 4)).isEqualTo(crc32(encoded, 0, encoded.length - 4));

        StorageManifest decoded = StorageManifest.decode(encoded);
        assertThat(decoded).isEqualTo(m1);

        m1.writeAtomic(tempDir);
        assertThat(Files.exists(tempDir.resolve("MANIFEST.tmp"))).isFalse();
        assertThat(StorageManifest.read(tempDir.resolve("MANIFEST"))).isEqualTo(m1);

        StorageManifest m2 = new StorageManifest(4L, 50L, m1.segments(), "wal-000004.log", 51L);
        m2.writeAtomic(tempDir);
        assertThat(StorageManifest.read(tempDir.resolve("MANIFEST"))).isEqualTo(m2);
        WalWriter.fsyncDir(tempDir);

        assertThatThrownBy(() -> new StorageManifest(0L, 0L, List.of(new SegmentEntry("seg-1.seg", 100L, 1)), "wal-000001.log", 1L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 0L, List.of(new SegmentEntry("../seg-000001.seg", 100L, 1)), "wal-000001.log", 1L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 0L, List.of(), "wal.log", 1L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 0L, List.of(new SegmentEntry("seg-000001.seg\n", 100L, 1)), "wal-000001.log", 1L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 0L, List.of(), "wal-000001.log\n", 1L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, Long.MAX_VALUE, List.of(), "wal-000001.log", Long.MIN_VALUE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 0L, java.util.Collections.singletonList(null), "wal-000001.log", 1L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 10L, List.of(), "wal-000001.log", 10L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StorageManifest(0L, 0L,
            List.of(new SegmentEntry("seg-000001.seg", 100L, 1), new SegmentEntry("seg-000001.seg", 100L, 1)),
            "wal-000001.log", 1L))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("StorageManifest.decode throws IOException on every truncation, bit flip, and bounds attack")
    void manifestTruncationFlipAndBoundsFailWithIOException() throws IOException {
        StorageManifest m = new StorageManifest(
            1L,
            10L,
            List.of(new SegmentEntry("seg-000001.seg", 200L, 555)),
            "wal-000002.log",
            11L
        );
        byte[] good = m.encode();

        for (int len = 0; len < good.length; len++) {
            byte[] slice = new byte[len];
            System.arraycopy(good, 0, slice, 0, len);
            assertThrows(IOException.class, () -> StorageManifest.decode(slice),
                "Expected IOException at manifest truncation len=" + len);
        }

        for (int pos = 0; pos < good.length; pos++) {
            byte[] flipped = good.clone();
            flipped[pos] ^= 0x01;
            assertThrows(IOException.class, () -> StorageManifest.decode(flipped),
                "Expected IOException at manifest bit flip pos=" + pos);
        }

        byte[] hugeSegCount = good.clone();
        ByteBuffer.wrap(hugeSegCount).order(ByteOrder.LITTLE_ENDIAN).putInt(28, Integer.MAX_VALUE);
        assertInvalidManifestWithValidCrc(hugeSegCount);

        byte[] negSegCount = good.clone();
        ByteBuffer.wrap(negSegCount).order(ByteOrder.LITTLE_ENDIAN).putInt(28, -1);
        assertInvalidManifestWithValidCrc(negSegCount);

        byte[] hugeUtf8Len = good.clone();
        ByteBuffer.wrap(hugeUtf8Len).order(ByteOrder.LITTLE_ENDIAN).putInt(32, Integer.MAX_VALUE);
        assertInvalidManifestWithValidCrc(hugeUtf8Len);

        byte[] badFlags = good.clone();
        ByteBuffer.wrap(badFlags).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 2);
        assertInvalidManifestWithValidCrc(badFlags);

        byte[] trailingByte = new byte[good.length + 1];
        System.arraycopy(good, 0, trailingByte, 0, good.length - 4);
        assertInvalidManifestWithValidCrc(trailingByte);

        byte[] badFirstLsn = good.clone();
        ByteBuffer.wrap(badFirstLsn).order(ByteOrder.LITTLE_ENDIAN).putLong(good.length - 12, 999L);
        assertInvalidManifestWithValidCrc(badFirstLsn);

        byte[] badSegName = good.clone();
        badSegName[36] = 'X';
        assertInvalidManifestWithValidCrc(badSegName);
    }

    private void assertInvalidSegmentWithValidCrc(byte[] bytes, int expectedDim) throws IOException {
        int crc = crc32(bytes, 0, bytes.length - 4);
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.length - 4, crc);
        Path p = tempDir.resolve("crafted-" + System.nanoTime() + ".seg");
        Files.write(p, bytes);
        assertThrows(IOException.class, () -> SealedSegment.openAndVerify(p, expectedDim, bytes.length, crc));
        Files.deleteIfExists(p);
    }

    private void assertInvalidManifestWithValidCrc(byte[] bytes) {
        int crc = crc32(bytes, 0, bytes.length - 4);
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.length - 4, crc);
        assertThrows(IOException.class, () -> StorageManifest.decode(bytes));
    }

    private static int crc32(byte[] data, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(data, off, len);
        return (int) crc.getValue();
    }
}
