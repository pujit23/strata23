package tech.pujit.strata.storage.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/**
 * Sequential binary Write-Ahead Log reader with header validation,
 * CRC32 verification, and torn-tail vs. mid-log corruption classification.
 */
public final class WalReader {

    public record Entry(long lsn, WalRecordType type, long pointId, float[] vector) {
    }

    public record ScanResult(long validEndOffset, long lastLsn, boolean truncatedTail) {
    }

    private WalReader() {
    }

    /**
     * Scans a WAL file sequentially. Call only when no writer is open on {@code path};
     * recovery paths holding an active lock must use {@link #scanChannel}.
     */
    public static ScanResult scan(Path path, int expectedDim, Consumer<Entry> consumer) throws IOException {
        if (path == null || consumer == null) {
            throw new IllegalArgumentException("Path and consumer must not be null");
        }
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            return scanChannel(ch, expectedDim, consumer);
        }
    }

    static ScanResult scanChannel(FileChannel ch, int expectedDim, Consumer<Entry> consumer) throws IOException {
        if (expectedDim < 0) {
            throw new IllegalArgumentException("expectedDim must be non-negative: " + expectedDim);
        }
        long fileSize = ch.size();
        if (fileSize == 0L) {
            return new ScanResult(0L, 0L, false);
        }
        if (fileSize < WalWriter.HEADER_BYTES) {
            verifyTornHeaderPrefix(ch, (int) fileSize);
            return new ScanResult(0L, 0L, true);
        }
        readAndVerifyHeader(ch);

        long pos = WalWriter.HEADER_BYTES;
        long expectedLsn = 1L;

        while (pos < fileSize) {
            long rem = fileSize - pos;
            if (rem < Integer.BYTES) {
                return new ScanResult(pos, expectedLsn - 1L, true);
            }
            byte[] lenBytes = readBytesAt(ch, pos, Integer.BYTES);
            int bodyLen = ByteBuffer.wrap(lenBytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
            long frameBytes = 8L + bodyLen;
            if (bodyLen < WalWriter.DELETE_BODY_BYTES || bodyLen > WalWriter.MAX_RECORD_BYTES || frameBytes > rem) {
                return classifyFailure(ch, fileSize, pos, expectedLsn, expectedDim);
            }
            int fLen = (int) frameBytes;
            byte[] frameArr = readBytesAt(ch, pos, fLen);
            int expectedCrc = ByteBuffer.wrap(frameArr, 4 + bodyLen, Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (WalWriter.crc32(frameArr, 0, 4 + bodyLen) != expectedCrc) {
                return classifyFailure(ch, fileSize, pos, expectedLsn, expectedDim);
            }
            consumer.accept(decodeChecked(frameArr, 0, bodyLen, expectedLsn, expectedDim));
            pos += fLen;
            expectedLsn++;
        }
        return new ScanResult(pos, expectedLsn - 1L, false);
    }

    static void readAndVerifyHeader(FileChannel ch) throws IOException {
        byte[] hdr = readBytesAt(ch, 0L, WalWriter.HEADER_BYTES);
        ByteBuffer b = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt() != WalWriter.MAGIC) {
            throw new IOException("Invalid WAL magic");
        }
        if (b.getInt() != WalWriter.VERSION) {
            throw new IOException("Unsupported WAL version");
        }
    }

    private static void verifyTornHeaderPrefix(FileChannel ch, int len) throws IOException {
        ByteBuffer expected = ByteBuffer.allocate(WalWriter.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        expected.putInt(WalWriter.MAGIC);
        expected.putInt(WalWriter.VERSION);
        byte[] actual = readBytesAt(ch, 0L, len);
        for (int i = 0; i < len; i++) {
            if (actual[i] != expected.get(i)) {
                throw new IOException("Invalid WAL magic prefix in short header");
            }
        }
    }

    private static Entry decodeChecked(byte[] arr, int off, int bodyLen, long expectedLsn, int expectedDim) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(arr, off + 4, bodyLen).order(ByteOrder.LITTLE_ENDIAN);
        long lsn = b.getLong();
        if (lsn != expectedLsn) {
            throw new IOException("Non-monotonic or gap LSN: expected " + expectedLsn + ", got " + lsn);
        }
        byte type = b.get();
        long pointId = b.getLong();
        if (type == WalWriter.TYPE_DELETE) {
            if (bodyLen != WalWriter.DELETE_BODY_BYTES) {
                throw new IOException("Invalid DELETE length: " + bodyLen);
            }
            return new Entry(lsn, WalRecordType.DELETE, pointId, null);
        }
        if (type == WalWriter.TYPE_UPSERT) {
            if (bodyLen < WalWriter.UPSERT_HEADER_BYTES + Float.BYTES) {
                throw new IOException("Invalid UPSERT length: " + bodyLen);
            }
            int dim = b.getInt();
            if (dim < 1 || WalWriter.UPSERT_HEADER_BYTES + (long) dim * Float.BYTES != bodyLen) {
                throw new IOException("Corrupt UPSERT dimension: " + dim);
            }
            if (expectedDim > 0 && dim != expectedDim) {
                throw new IOException("WAL dimension mismatch: expected " + expectedDim + ", got " + dim);
            }
            float[] vec = new float[dim];
            for (int i = 0; i < dim; i++) {
                float v = b.getFloat();
                if (!Float.isFinite(v)) {
                    throw new IOException("WAL record contains non-finite float");
                }
                vec[i] = v;
            }
            return new Entry(lsn, WalRecordType.UPSERT, pointId, vec);
        }
        throw new IOException("Unknown or unsupported WAL record type: " + type);
    }

    private static ScanResult classifyFailure(FileChannel ch, long fileSize, long pos, long expectedLsn, int expectedDim)
        throws IOException {
        long rem = fileSize - pos;
        if (rem > WalWriter.MAX_FRAME_BYTES) {
            throw new IOException("Mid-log corruption at offset " + pos);
        }
        int len = (int) rem;
        byte[] tail = readBytesAt(ch, pos, len);
        ByteBuffer b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        for (int q = 1; q <= len - (8 + WalWriter.DELETE_BODY_BYTES); q++) {
            int lq = b.getInt(q);
            if (lq < WalWriter.DELETE_BODY_BYTES || lq > WalWriter.MAX_RECORD_BYTES || q + 8L + lq > len) {
                continue;
            }
            byte tq = b.get(q + 12);
            if (!matchesTypeShape(b, q, lq, tq, expectedDim)) {
                continue;
            }
            long lsnQ = b.getLong(q + 4);
            if (lsnQ > expectedLsn && WalWriter.crc32(tail, q, 4 + lq) == b.getInt(q + 4 + lq)) {
                throw new IOException("Mid-log corruption at offset " + pos + " before valid LSN " + lsnQ);
            }
        }
        return new ScanResult(pos, expectedLsn - 1L, true);
    }

    private static boolean matchesTypeShape(ByteBuffer b, int q, int lq, byte tq, int expectedDim) {
        if (tq == WalWriter.TYPE_DELETE) {
            return lq == WalWriter.DELETE_BODY_BYTES;
        }
        if (tq != WalWriter.TYPE_UPSERT || lq < WalWriter.UPSERT_HEADER_BYTES + Float.BYTES) {
            return false;
        }
        int dim = b.getInt(q + 21);
        if (dim < 1 || WalWriter.UPSERT_HEADER_BYTES + (long) dim * Float.BYTES != lq) {
            return false;
        }
        if (expectedDim > 0 && dim != expectedDim) {
            return false;
        }
        for (int i = 0; i < dim; i++) {
            if (!Float.isFinite(b.getFloat(q + 25 + i * 4))) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readBytesAt(FileChannel ch, long pos, int len) throws IOException {
        byte[] out = new byte[len];
        ByteBuffer buf = ByteBuffer.wrap(out);
        ch.position(pos);
        while (buf.hasRemaining()) {
            int n = ch.read(buf);
            if (n < 0) {
                throw new IOException("Unexpected EOF at offset " + (pos + buf.position()));
            }
        }
        return out;
    }
}
