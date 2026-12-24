package tech.pujit.strata.storage.segment;

import tech.pujit.strata.storage.wal.WalWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/**
 * Immutable memory-mapped binary vector segment with trailing tombstones and full-file CRC32.
 * Provides raw virtual byte access via {@link FileChannel#map}; scanning is linear, not indexed.
 */
public final class SealedSegment implements AutoCloseable {

    public static final int MAGIC = 0x47455353; // "SSEG" LE
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 64;
    public static final int TOMBSTONE_BYTES = 16;
    public static final int TRAILER_BYTES = 4;
    public static final long MIN_FILE_BYTES = HEADER_BYTES + TRAILER_BYTES;
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @FunctionalInterface
    public interface VectorEntrySink {
        void accept(long pointId, float[] vector);
    }

    public record Tombstone(long pointId, long deletedAtLsn) {
    }

    public record WriteResult(long fileSize, int crc32) {
    }

    private final Arena arena;
    private final MemorySegment mapped;
    private final int dimension;
    private final int entryCount;
    private final int tombstoneCount;
    private final long minLsn;
    private final long maxLsn;
    private final long idsOffset;
    private final AtomicBoolean closed = new AtomicBoolean();

    private SealedSegment(
        Arena arena, MemorySegment mapped, int dimension, int entryCount,
        int tombstoneCount, long minLsn, long maxLsn, long idsOffset
    ) {
        this.arena = arena;
        this.mapped = mapped;
        this.dimension = dimension;
        this.entryCount = entryCount;
        this.tombstoneCount = tombstoneCount;
        this.minLsn = minLsn;
        this.maxLsn = maxLsn;
        this.idsOffset = idsOffset;
    }

    public int dimension() {
        return dimension;
    }

    public int entryCount() {
        return entryCount;
    }

    public int tombstoneCount() {
        return tombstoneCount;
    }

    public long minLsn() {
        return minLsn;
    }

    public long maxLsn() {
        return maxLsn;
    }

    public long fileSize() {
        return mapped.byteSize();
    }

    public MemorySegment mappedVectors() {
        ensureOpen();
        return mapped;
    }

    public long vectorOffsetBytes(int slot) {
        ensureOpen();
        Objects.checkIndex(slot, entryCount);
        return HEADER_BYTES + (long) slot * dimension * Float.BYTES;
    }

    public long pointIdAt(int slot) {
        ensureOpen();
        Objects.checkIndex(slot, entryCount);
        return mapped.get(LONG_LE, idsOffset + (long) slot * Long.BYTES);
    }

    public Tombstone tombstoneAt(int index) {
        ensureOpen();
        Objects.checkIndex(index, tombstoneCount);
        long off = idsOffset + (long) entryCount * Long.BYTES + (long) index * TOMBSTONE_BYTES;
        return new Tombstone(mapped.get(LONG_LE, off), mapped.get(LONG_LE, off + Long.BYTES));
    }

    /** Writes a sealed segment atomically via a temporary file, force(true), rename, and dir fsync. */
    public static WriteResult write(
        Path finalPath, int dim, long minLsn, long maxLsn, int entryCount,
        Consumer<VectorEntrySink> entries, List<Tombstone> tombstones
    ) throws IOException {
        validateWriteArgs(finalPath, dim, minLsn, maxLsn, entryCount, entries, tombstones);
        Path tmp = finalPath.resolveSibling(finalPath.getFileName() + ".tmp");
        long[] ids = new long[entryCount];
        CRC32 crc = new CRC32();
        ByteBuffer buf = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN);
        try {
            long size;
            int digest;
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                buf.putInt(MAGIC).putInt(VERSION).putInt(0).putInt(dim).putInt(entryCount).putInt(tombstones.size());
                buf.putLong(minLsn).putLong(maxLsn);
                buf.position(HEADER_BYTES);
                int[] seen = {0};
                entries.accept((id, vec) -> writeVector(ch, crc, buf, ids, seen, entryCount, dim, id, vec));
                if (seen[0] != entryCount) {
                    throw new IllegalArgumentException("Expected " + entryCount + " entries, got " + seen[0]);
                }
                for (long id : ids) {
                    ensureSpace(ch, crc, buf, Long.BYTES);
                    buf.putLong(id);
                }
                for (Tombstone t : tombstones) {
                    ensureSpace(ch, crc, buf, TOMBSTONE_BYTES);
                    buf.putLong(t.pointId()).putLong(t.deletedAtLsn());
                }
                flushChunk(ch, crc, buf);
                digest = (int) crc.getValue();
                ByteBuffer trailer = ByteBuffer.allocate(TRAILER_BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(digest).flip();
                WalWriter.writeFully(ch, trailer);
                ch.force(true);
                size = ch.position();
            }
            Files.move(tmp, finalPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            WalWriter.fsyncDir(finalPath.getParent());
            return new WriteResult(size, digest);
        } catch (UncheckedIOException uio) {
            WalWriter.deleteQuietly(tmp, uio);
            throw uio.getCause();
        } catch (Throwable t) {
            WalWriter.deleteQuietly(tmp, t);
            throw t;
        }
    }

    /** Verifies segment framing, expected metadata, full-file CRC32, and maps file read-only. */
    public static SealedSegment openAndVerify(Path path, int expectedDim, long expectedFileSize, int expectedCrc32)
        throws IOException {
        if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) {
            throw new IOException("SealedSegment requires a little-endian host byte order");
        }
        if (expectedDim < 1 || expectedDim > WalWriter.MAX_DIM) {
            throw new IllegalArgumentException("Expected dimension out of range: " + expectedDim);
        }
        if (path == null || !Files.isRegularFile(path)) {
            throw new IOException("Missing sealed segment file: " + path);
        }
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            long actualSize = ch.size();
            if (actualSize < MIN_FILE_BYTES || actualSize != expectedFileSize) {
                throw new IOException("Segment size mismatch for " + path + ": actual=" + actualSize + ", expected=" + expectedFileSize);
            }
            ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            readFully(ch, hdr, path);
            hdr.flip();
            int magic = hdr.getInt();
            int ver = hdr.getInt();
            int flags = hdr.getInt();
            int dim = hdr.getInt();
            int entryCount = hdr.getInt();
            int tombCount = hdr.getInt();
            long minLsn = hdr.getLong();
            long maxLsn = hdr.getLong();
            if (magic != MAGIC || ver != VERSION || flags != 0 || dim < 1 || dim > WalWriter.MAX_DIM || dim != expectedDim
                || entryCount < 0 || tombCount < 0 || (entryCount == 0 && tombCount == 0) || minLsn < 1L || maxLsn < minLsn) {
                throw new IOException("Corrupt segment header in " + path);
            }
            while (hdr.hasRemaining()) {
                if (hdr.get() != 0) {
                    throw new IOException("Non-zero reserved header byte in " + path);
                }
            }
            long idsOff = checkedSegmentLayout(dim, entryCount, tombCount, actualSize, path);
            int fileCrc = computeFileCrc(ch, hdr.array(), actualSize, path);
            if (fileCrc != expectedCrc32) {
                throw new IOException("Segment CRC32 mismatch in " + path);
            }
            Arena arena = Arena.ofShared();
            try {
                MemorySegment mapped = ch.map(FileChannel.MapMode.READ_ONLY, 0L, actualSize, arena);
                SealedSegment seg = new SealedSegment(arena, mapped, dim, entryCount, tombCount, minLsn, maxLsn, idsOff);
                for (int i = 0; i < tombCount; i++) {
                    long delLsn = seg.tombstoneAt(i).deletedAtLsn();
                    if (delLsn < minLsn || delLsn > maxLsn) {
                        throw new IOException("Tombstone LSN out of segment bounds in " + path);
                    }
                }
                return seg;
            } catch (Throwable t) {
                arena.close();
                throw t;
            }
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            arena.close();
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("SealedSegment is closed");
        }
    }

    private static void validateWriteArgs(
        Path finalPath, int dim, long minLsn, long maxLsn, int entryCount,
        Consumer<VectorEntrySink> entries, List<Tombstone> tombstones
    ) {
        if (finalPath == null || entries == null || tombstones == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }
        if (dim < 1 || dim > WalWriter.MAX_DIM || entryCount < 0 || minLsn < 1L || maxLsn < minLsn) {
            throw new IllegalArgumentException("Invalid segment dimensions, count, or LSN bounds");
        }
        if (entryCount == 0 && tombstones.isEmpty()) {
            throw new IllegalArgumentException("Segment cannot be completely empty");
        }
        for (Tombstone t : tombstones) {
            if (t == null || t.deletedAtLsn() < minLsn || t.deletedAtLsn() > maxLsn) {
                throw new IllegalArgumentException("Invalid tombstone entry or LSN range");
            }
        }
    }

    private static void writeVector(
        FileChannel ch, CRC32 crc, ByteBuffer buf, long[] ids, int[] seen, int expectedCount, int dim, long id, float[] vec
    ) {
        int idx = seen[0];
        if (idx >= expectedCount || vec == null || vec.length != dim) {
            throw new IllegalArgumentException("Invalid vector or entry count exceeded at index " + idx);
        }
        ids[idx] = id;
        for (float v : vec) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException("Non-finite float value in vector for pointId=" + id);
            }
            try {
                ensureSpace(ch, crc, buf, Float.BYTES);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            buf.putFloat(v);
        }
        seen[0] = idx + 1;
    }

    private static void ensureSpace(FileChannel ch, CRC32 crc, ByteBuffer buf, int needed) throws IOException {
        if (buf.remaining() < needed) {
            flushChunk(ch, crc, buf);
        }
    }

    private static void flushChunk(FileChannel ch, CRC32 crc, ByteBuffer buf) throws IOException {
        buf.flip();
        if (buf.hasRemaining()) {
            crc.update(buf.array(), 0, buf.limit());
            WalWriter.writeFully(ch, buf);
        }
        buf.clear();
    }

    private static long checkedSegmentLayout(int dim, int entryCount, int tombCount, long actualSize, Path path) throws IOException {
        try {
            long vecBytes = Math.multiplyExact((long) entryCount, (long) dim * Float.BYTES);
            long idsOff = Math.addExact(HEADER_BYTES, vecBytes);
            long tombsOff = Math.addExact(idsOff, Math.multiplyExact((long) entryCount, Long.BYTES));
            long trailerOff = Math.addExact(tombsOff, Math.multiplyExact((long) tombCount, TOMBSTONE_BYTES));
            if (Math.addExact(trailerOff, TRAILER_BYTES) != actualSize) {
                throw new IOException("Segment size mismatch with header counts in " + path);
            }
            return idsOff;
        } catch (ArithmeticException e) {
            throw new IOException("Segment size overflow in " + path, e);
        }
    }

    private static int computeFileCrc(FileChannel ch, byte[] headerBytes, long actualSize, Path path) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(headerBytes, 0, HEADER_BYTES);
        long remaining = actualSize - HEADER_BYTES - TRAILER_BYTES;
        ByteBuffer buf = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN);
        while (remaining > 0L) {
            buf.clear().limit((int) Math.min(buf.capacity(), remaining));
            readFully(ch, buf, path);
            crc.update(buf.array(), 0, buf.limit());
            remaining -= buf.limit();
        }
        buf.clear().limit(TRAILER_BYTES);
        readFully(ch, buf, path);
        buf.flip();
        int stored = buf.getInt();
        int computed = (int) crc.getValue();
        if (computed != stored) {
            throw new IOException("Segment file CRC32 failed in " + path);
        }
        return computed;
    }

    private static void readFully(FileChannel ch, ByteBuffer dst, Path path) throws IOException {
        while (dst.hasRemaining()) {
            if (ch.read(dst) < 0) {
                throw new IOException("Unexpected EOF reading " + path);
            }
        }
    }
}
