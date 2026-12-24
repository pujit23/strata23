package tech.pujit.strata.storage.wal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WalWriterReaderTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Header creation, empty/header-only/torn-header scan, and bad magic/version rejection")
    void testHeaderValidationAndTornHeader() throws IOException {
        Path emptyPath = tempDir.resolve("empty.wal");
        Files.createFile(emptyPath);
        WalReader.ScanResult emptyScan = WalReader.scan(emptyPath, 0, e -> { });
        assertThat(emptyScan).isEqualTo(new WalReader.ScanResult(0L, 0L, false));

        Path walPath = tempDir.resolve("header.wal");
        try (WalWriter writer = new WalWriter(walPath)) {
            assertThat(writer.nextLsn()).isEqualTo(1L);
            assertThat(writer.flushedLsn()).isEqualTo(0L);
        }
        assertThat(Files.size(walPath)).isEqualTo(8L);
        byte[] hdr = Files.readAllBytes(walPath);
        assertThat(hdr).containsExactly('S', 'T', 'R', 'A', 1, 0, 0, 0);

        WalReader.ScanResult hdrOnly = WalReader.scan(walPath, 0, e -> { });
        assertThat(hdrOnly).isEqualTo(new WalReader.ScanResult(8L, 0L, false));

        for (int len = 1; len < 8; len++) {
            Path tornHdr = tempDir.resolve("torn-" + len + ".wal");
            byte[] slice = new byte[len];
            System.arraycopy(hdr, 0, slice, 0, len);
            Files.write(tornHdr, slice);
            WalReader.ScanResult torn = WalReader.scan(tornHdr, 0, e -> { });
            assertThat(torn).isEqualTo(new WalReader.ScanResult(0L, 0L, true));
        }

        Path badMagic = tempDir.resolve("bad-magic.wal");
        Files.write(badMagic, new byte[]{'B', 'A', 'D', '!', 1, 0, 0, 0});
        assertThatThrownBy(() -> WalReader.scan(badMagic, 0, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("magic");

        Path shortBadMagic = tempDir.resolve("short-bad.wal");
        Files.write(shortBadMagic, new byte[]{'N', 'O', 'P'});
        assertThatThrownBy(() -> WalReader.scan(shortBadMagic, 0, e -> { }))
            .isInstanceOf(IOException.class);

        Path badVersion = tempDir.resolve("bad-ver.wal");
        Files.write(badVersion, new byte[]{'S', 'T', 'R', 'A', 2, 0, 0, 0});
        assertThatThrownBy(() -> WalReader.scan(badVersion, 0, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("version");
    }

    @Test
    @DisplayName("Round-trip UPSERT and DELETE matches hand-computed little-endian frame and CRC32 vector")
    void testHandComputedCrcVectorAndRoundTrip() throws IOException {
        Path walPath = tempDir.resolve("roundtrip.wal");
        try (WalWriter writer = new WalWriter(walPath)) {
            assertThat(writer.appendUpsert(7L, new float[]{1.0f, -2.5f})).isEqualTo(1L);
            assertThat(writer.appendDelete(7L)).isEqualTo(2L);
            assertThat(writer.flushedLsn()).isEqualTo(2L);
            assertThat(writer.nextLsn()).isEqualTo(3L);
        }

        byte[] raw = Files.readAllBytes(walPath);
        // Header (8) + UPSERT dim=2 (29 + 8 = 37) + DELETE (25) = 70 bytes
        assertThat(raw.length).isEqualTo(70);

        // Verify hand-built DELETE record at offset 45..69 (len=17, lsn=2, type=2, pointId=7, crc32)
        ByteBuffer hand = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
        hand.putInt(17);
        hand.putLong(2L);
        hand.put((byte) 2);
        hand.putLong(7L);
        CRC32 crc = new CRC32();
        crc.update(hand.array(), 0, 21);
        hand.putInt((int) crc.getValue());

        byte[] actualDelete = new byte[25];
        System.arraycopy(raw, 45, actualDelete, 0, 25);
        assertThat(actualDelete).containsExactly(hand.array());

        List<WalReader.Entry> entries = new ArrayList<>();
        WalReader.ScanResult res = WalReader.scan(walPath, 2, entries::add);
        assertThat(res).isEqualTo(new WalReader.ScanResult(70L, 2L, false));
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).lsn()).isEqualTo(1L);
        assertThat(entries.get(0).type()).isEqualTo(WalRecordType.UPSERT);
        assertThat(entries.get(0).pointId()).isEqualTo(7L);
        assertThat(entries.get(0).vector()).containsExactly(1.0f, -2.5f);
        assertThat(entries.get(1).lsn()).isEqualTo(2L);
        assertThat(entries.get(1).type()).isEqualTo(WalRecordType.DELETE);
        assertThat(entries.get(1).pointId()).isEqualTo(7L);
        assertThat(entries.get(1).vector()).isNull();
    }

    @Test
    @DisplayName("Partial writes drain completely, batched sync works, and write/force failure triggers fail-stop")
    void testPartialWritesSyncAndFailStop() throws IOException {
        Path partialPath = tempDir.resolve("partial.wal");
        int[] forceCalls = {0};
        FileChannel rawCh = FileChannel.open(
            partialPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        );
        FaultyFileChannel partialCh = new FaultyFileChannel(rawCh, 3, 0, 0, false, forceCalls);
        try (WalWriter writer = new WalWriter(partialCh, false)) {
            assertThat(writer.appendUpsert(1L, new float[]{3.0f, 4.0f})).isEqualTo(1L);
            assertThat(forceCalls[0]).isEqualTo(1); // initial header force only
            assertThat(writer.flushedLsn()).isEqualTo(0L);
            writer.sync();
            assertThat(forceCalls[0]).isEqualTo(2);
            assertThat(writer.flushedLsn()).isEqualTo(1L);
        }

        // Verify partial-read loop drains chunked reads (2 bytes per read)
        try (FileChannel rawRead = FileChannel.open(partialPath, StandardOpenOption.READ);
             FaultyFileChannel chunkedRead = new FaultyFileChannel(rawRead, 0, 2, 0, false, new int[1])) {
            List<WalReader.Entry> entries = new ArrayList<>();
            assertThat(WalReader.scanChannel(chunkedRead, 2, entries::add).lastLsn()).isEqualTo(1L);
            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).vector()).containsExactly(3.0f, 4.0f);
        }

        // Constructor header write failure (failWriteAtCall = 1) marks failed and releases lock
        Path hdrFailPath = tempDir.resolve("fail-hdr-write.wal");
        FileChannel hdrFailRaw = FileChannel.open(
            hdrFailPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        );
        FaultyFileChannel failOnHdr = new FaultyFileChannel(hdrFailRaw, 0, 0, 1, false, new int[1]);
        assertThatThrownBy(() -> new WalWriter(failOnHdr, true))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("simulated write failure");
        try (WalWriter cleanAfterHdrFail = new WalWriter(hdrFailPath, true)) {
            assertThat(cleanAfterHdrFail.nextLsn()).isEqualTo(1L);
        }

        // Fail-stop on write() error before record bytes reach disk (file remains 8 B header)
        Path writeFailPath = tempDir.resolve("failstop-write.wal");
        FileChannel writeFailRaw = FileChannel.open(
            writeFailPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        );
        FaultyFileChannel failOnWrite = new FaultyFileChannel(writeFailRaw, 0, 0, 2, false, new int[1]);
        WalWriter writerFailWrite = new WalWriter(failOnWrite, true);
        assertThatThrownBy(() -> writerFailWrite.appendDelete(9L))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("simulated write failure");
        assertThat(writerFailWrite.isFailed()).isTrue();
        assertThatThrownBy(() -> writerFailWrite.appendDelete(10L))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(writerFailWrite::sync)
            .isInstanceOf(IllegalStateException.class);
        // Channel and lock were released on fail-stop, so a header-only reopen succeeds
        try (WalWriter reopenedClean = new WalWriter(writeFailPath, true)) {
            assertThat(reopenedClean.nextLsn()).isEqualTo(1L);
        }

        // Fail-stop on force(true) error after write() wrote 25 B record (file size 33 B > 8 B)
        Path failPath = tempDir.resolve("failstop-force.wal");
        FileChannel failRaw = FileChannel.open(
            failPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        );
        FaultyFileChannel failOnForce = new FaultyFileChannel(failRaw, 0, 0, 0, true, new int[1]);
        WalWriter failing = new WalWriter(failOnForce, true);
        assertThatThrownBy(() -> failing.appendDelete(9L))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("simulated force failure");
        assertThat(failing.isFailed()).isTrue();
        assertThatThrownBy(() -> failing.appendDelete(10L))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(failing::sync)
            .isInstanceOf(IllegalStateException.class);
        // Direct header-only open refuses unrecovered 33 B log, while recovery scan + attachRecovered succeeds and acquires the released lock
        assertThatThrownBy(() -> new WalWriter(failPath, true))
            .isInstanceOf(IllegalStateException.class);
        try (FileChannel recCh = FileChannel.open(failPath, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            java.nio.channels.FileLock lock = WalWriter.acquireLock(recCh);
            List<WalReader.Entry> recEntries = new ArrayList<>();
            WalReader.ScanResult rec = WalReader.scanChannel(recCh, 0, recEntries::add);
            assertThat(rec.lastLsn()).isEqualTo(1L);
            assertThat(recEntries).hasSize(1);
            try (WalWriter recovered = WalWriter.attachRecovered(recCh, lock, rec.lastLsn() + 1L, rec.validEndOffset(), true)) {
                assertThat(recovered.appendDelete(10L)).isEqualTo(2L);
            }
        }
    }

    @Test
    @DisplayName("Reader classifies torn tail vs mid-log corruption, bounds, LSN, types, floats, and forward-probe false positive")
    void testReaderCorruptionAndEdgeCases() throws IOException {
        Path walPath = tempDir.resolve("multi.wal");
        try (WalWriter writer = new WalWriter(walPath)) {
            writer.appendUpsert(1L, new float[]{1.0f, 2.0f});
            writer.appendUpsert(2L, new float[]{3.0f, 4.0f});
            writer.appendDelete(1L);
        }
        byte[] valid = Files.readAllBytes(walPath);

        // Torn length / payload / CRC on last record -> torn tail
        for (int cut : new int[]{valid.length - 1, valid.length - 4, valid.length - 10, valid.length - 23}) {
            Path p = tempDir.resolve("cut-" + cut + ".wal");
            Files.write(p, java.util.Arrays.copyOf(valid, cut));
            List<WalReader.Entry> out = new ArrayList<>();
            WalReader.ScanResult r = WalReader.scan(p, 2, out::add);
            assertThat(r.truncatedTail()).isTrue();
            assertThat(r.lastLsn()).isEqualTo(2L);
            assertThat(out).hasSize(2);
        }

        // Last-record CRC flip or last-record length > MAX -> torn tail recovering records 1..2
        byte[] lastCrcFlip = valid.clone();
        lastCrcFlip[lastCrcFlip.length - 1] ^= 0x01;
        Path lastCrcPath = tempDir.resolve("last-crc-flip.wal");
        Files.write(lastCrcPath, lastCrcFlip);
        List<WalReader.Entry> lastCrcOut = new ArrayList<>();
        WalReader.ScanResult lastCrcRes = WalReader.scan(lastCrcPath, 2, lastCrcOut::add);
        assertThat(lastCrcRes.truncatedTail()).isTrue();
        assertThat(lastCrcRes.lastLsn()).isEqualTo(2L);
        assertThat(lastCrcOut).hasSize(2);

        byte[] lastLenFlip = valid.clone();
        lastLenFlip[valid.length - 25 + 3] = 0x7F;
        Path lastLenPath = tempDir.resolve("last-len-max.wal");
        Files.write(lastLenPath, lastLenFlip);
        WalReader.ScanResult lastLenRes = WalReader.scan(lastLenPath, 2, e -> { });
        assertThat(lastLenRes.truncatedTail()).isTrue();
        assertThat(lastLenRes.lastLsn()).isEqualTo(2L);

        // Flip a byte in record 1 (mid-log) -> loud IOException
        byte[] midCorrupt = valid.clone();
        midCorrupt[16] ^= 0x01;
        Path midPath = tempDir.resolve("mid.wal");
        Files.write(midPath, midCorrupt);
        assertThatThrownBy(() -> WalReader.scan(midPath, 2, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Mid-log corruption");

        // Flip length of record 1 to exceed MAX_RECORD_BYTES -> still fails loudly because record 2 & 3 follow
        byte[] lenCorrupt = valid.clone();
        lenCorrupt[11] = 0x7F;
        Path lenPath = tempDir.resolve("len-max.wal");
        Files.write(lenPath, lenCorrupt);
        assertThatThrownBy(() -> WalReader.scan(lenPath, 2, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Mid-log corruption");

        // Valid CRC but non-monotonic/gap LSN fails loudly
        Path lsnGapPath = tempDir.resolve("lsn-gap.wal");
        writeRawSingleFrame(lsnGapPath, 2L, (byte) 2, 7L, null);
        assertThatThrownBy(() -> WalReader.scan(lsnGapPath, 0, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("LSN");

        // Valid CRC with CHECKPOINT (3) or unknown type (99) fails loudly
        for (byte badType : new byte[]{3, 99}) {
            Path typePath = tempDir.resolve("type-" + badType + ".wal");
            writeRawSingleFrame(typePath, 1L, badType, 7L, null);
            assertThatThrownBy(() -> WalReader.scan(typePath, 0, e -> { }))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("type");
        }

        // Valid CRC with NaN float or dim mismatch fails loudly
        Path nanPath = tempDir.resolve("nan.wal");
        writeRawSingleFrame(nanPath, 1L, (byte) 1, 7L, new float[]{Float.NaN, 1.0f});
        assertThatThrownBy(() -> WalReader.scan(nanPath, 2, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("finite");
        assertThatThrownBy(() -> WalReader.scan(walPath, 4, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("dimension");
        assertThatThrownBy(() -> WalReader.scan(walPath, -1, e -> { }))
            .isInstanceOf(IllegalArgumentException.class);

        // Valid CRC DELETE with wrong bodyLen (21 instead of 17) fails loudly
        Path badDelLenPath = tempDir.resolve("bad-del-len.wal");
        ByteBuffer badDel = ByteBuffer.allocate(8 + 8 + 21).order(ByteOrder.LITTLE_ENDIAN);
        badDel.putInt(0x41525453).putInt(1).putInt(21).putLong(1L).put((byte) 2).putLong(7L).putInt(0);
        CRC32 badDelCrc = new CRC32();
        badDelCrc.update(badDel.array(), 8, 25);
        badDel.putInt((int) badDelCrc.getValue());
        Files.write(badDelLenPath, badDel.array());
        assertThatThrownBy(() -> WalReader.scan(badDelLenPath, 0, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Invalid DELETE length");

        // Documented forward-probe false-positive: a torn record whose raw payload bytes contain a valid CRC frame with lsn > expectedLsn
        Path fpPath = tempDir.resolve("forward-probe-fp.wal");
        ByteBuffer inner = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
        inner.putInt(17);
        inner.putLong(2L);
        inner.put((byte) 2);
        inner.putLong(99L);
        CRC32 innerCrc = new CRC32();
        innerCrc.update(inner.array(), 0, 21);
        inner.putInt((int) innerCrc.getValue());

        ByteBuffer full = ByteBuffer.allocate(8 + 21 + 25).order(ByteOrder.LITTLE_ENDIAN);
        full.putInt(0x41525453);
        full.putInt(1);
        // Outer torn/corrupt record claims bodyLen=999 (> remaining) at offset 8
        full.putInt(999);
        full.putLong(1L);
        full.put((byte) 1);
        full.putLong(1L);
        full.put(inner.array());
        Files.write(fpPath, full.array());
        assertThatThrownBy(() -> WalReader.scan(fpPath, 0, e -> { }))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Mid-log corruption");
    }

    @Test
    @DisplayName("Single-writer lock rejects second open, close is idempotent, and use-after-close throws")
    void testLockLifecycleAndValidation() throws IOException {
        Path walPath = tempDir.resolve("lock.wal");
        WalWriter w1 = new WalWriter(walPath);
        w1.appendUpsert(1L, new float[]{1.0f});

        assertThatThrownBy(() -> new WalWriter(walPath))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("locked");

        // Validation errors happen without throwing after close or corrupting LSN
        assertThatThrownBy(() -> w1.appendUpsert(2L, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> w1.appendUpsert(2L, new float[0]))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> w1.appendUpsert(2L, new float[WalWriter.MAX_DIM + 1]))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> w1.appendUpsert(2L, new float[]{Float.POSITIVE_INFINITY}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(w1.nextLsn()).isEqualTo(2L);

        // Direct open of 4-byte torn header fails and releases lock
        Path tornDirect = tempDir.resolve("torn-direct.wal");
        Files.write(tornDirect, new byte[]{'S', 'T', 'R', 'A'});
        assertThatThrownBy(() -> new WalWriter(tornDirect))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Torn WAL header");

        w1.close();
        w1.close(); // idempotent

        assertThatThrownBy(() -> w1.appendDelete(1L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> w1.appendUpsert(2L, new float[]{1.0f})).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(w1::sync).isInstanceOf(IllegalStateException.class);

        // Non-empty WAL rejected by plain constructor unless recovered
        assertThatThrownBy(() -> new WalWriter(walPath))
            .isInstanceOf(IllegalStateException.class);
    }

    private static void writeRawSingleFrame(Path path, long lsn, byte type, long pointId, float[] vec) throws IOException {
        int bodyLen = vec == null ? 17 : 21 + vec.length * 4;
        ByteBuffer buf = ByteBuffer.allocate(8 + 8 + bodyLen).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0x41525453);
        buf.putInt(1);
        buf.putInt(bodyLen);
        buf.putLong(lsn);
        buf.put(type);
        buf.putLong(pointId);
        if (vec != null) {
            buf.putInt(vec.length);
            for (float v : vec) {
                buf.putFloat(v);
            }
        }
        CRC32 crc = new CRC32();
        crc.update(buf.array(), 8, 4 + bodyLen);
        buf.putInt((int) crc.getValue());
        Files.write(path, buf.array());
    }

    private static final class FaultyFileChannel extends FileChannel {
        private final FileChannel delegate;
        private final int maxWriteChunk;
        private final int maxReadChunk;
        private final int failWriteAtCall;
        private final boolean failForce;
        private final int[] forceCount;
        private int writeCount;

        FaultyFileChannel(
            FileChannel delegate,
            int maxWriteChunk,
            int maxReadChunk,
            int failWriteAtCall,
            boolean failForce,
            int[] forceCount
        ) {
            this.delegate = delegate;
            this.maxWriteChunk = maxWriteChunk;
            this.maxReadChunk = maxReadChunk;
            this.failWriteAtCall = failWriteAtCall;
            this.failForce = failForce;
            this.forceCount = forceCount;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            if (maxReadChunk > 0 && dst.remaining() > maxReadChunk) {
                int savedLimit = dst.limit();
                dst.limit(dst.position() + maxReadChunk);
                int n = delegate.read(dst);
                dst.limit(savedLimit);
                return n;
            }
            return delegate.read(dst);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            writeCount++;
            if (failWriteAtCall > 0 && writeCount >= failWriteAtCall && src.remaining() > 0) {
                throw new IOException("simulated write failure");
            }
            if (maxWriteChunk > 0 && src.remaining() > maxWriteChunk) {
                int savedLimit = src.limit();
                src.limit(src.position() + maxWriteChunk);
                int n = delegate.write(src);
                src.limit(savedLimit);
                return n;
            }
            return delegate.write(src);
        }

        @Override
        public void force(boolean metaData) throws IOException {
            forceCount[0]++;
            if (failForce && forceCount[0] >= 2) {
                throw new IOException("simulated force failure");
            }
            delegate.force(metaData);
        }

        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return delegate.read(dsts, offset, length); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }
        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return delegate.write(srcs, offset, length); }
        @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws IOException { delegate.position(newPosition); return this; }
        @Override public long size() throws IOException { return delegate.size(); }
        @Override public FileChannel truncate(long size) throws IOException { delegate.truncate(size); return this; }
        @Override public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) throws IOException { return delegate.transferFrom(src, position, count); }
        @Override public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
        @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
        @Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }
        @Override protected void implCloseChannel() throws IOException { delegate.close(); }
    }
}
