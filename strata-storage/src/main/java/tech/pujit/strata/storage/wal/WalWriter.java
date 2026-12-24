package tech.pujit.strata.storage.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;

/**
 * Single-writer binary Write-Ahead Log appender using little-endian framing,
 * CRC32 checksums, exclusive file locking, and optional per-append {@code force(true)}.
 */
public final class WalWriter implements AutoCloseable {

    static final int MAGIC = 0x41525453; // ASCII "STRA" in little-endian
    static final int VERSION = 1;
    static final int HEADER_BYTES = 8;
    static final byte TYPE_UPSERT = 1;
    static final byte TYPE_DELETE = 2;
    static final int DELETE_BODY_BYTES = 17;
    static final int UPSERT_HEADER_BYTES = 21;
    static final int MAX_RECORD_BYTES = 1_048_576;
    static final int MAX_FRAME_BYTES = 8 + MAX_RECORD_BYTES;
    public static final int MAX_DIM = (MAX_RECORD_BYTES - UPSERT_HEADER_BYTES) / Float.BYTES;

    private final FileChannel channel;
    private final FileLock lock;
    private final boolean syncOnAppend;
    private long nextLsn;
    private long flushedLsn;
    private boolean closed;
    private boolean failed;

    public WalWriter(Path path) throws IOException {
        this(path, true);
    }

    public WalWriter(Path path, boolean syncOnAppend) throws IOException {
        this(openChannel(path), syncOnAppend);
    }

    WalWriter(FileChannel channel, boolean syncOnAppend) throws IOException {
        if (channel == null) {
            throw new IllegalArgumentException("FileChannel must not be null");
        }
        FileLock acquired;
        try {
            acquired = acquireLock(channel);
        } catch (Throwable t) {
            closeChannelQuietly(channel, t);
            throw t;
        }
        this.channel = channel;
        this.lock = acquired;
        this.syncOnAppend = syncOnAppend;
        try {
            long size = channel.size();
            if (size == 0L) {
                writeHeader(channel);
            } else if (size == HEADER_BYTES) {
                WalReader.readAndVerifyHeader(channel);
                channel.position(HEADER_BYTES);
            } else if (size < HEADER_BYTES) {
                throw new IOException("Torn WAL header must be recovered first: size=" + size);
            } else {
                throw new IllegalStateException("Non-empty WAL must be opened via recovery: size=" + size);
            }
            this.nextLsn = 1L;
            this.flushedLsn = 0L;
        } catch (Throwable t) {
            failStop(t);
            throw t;
        }
    }

    private WalWriter(FileChannel channel, FileLock lock, long nextLsn, long appendPos, boolean syncOnAppend) throws IOException {
        this.channel = channel;
        this.lock = lock;
        this.syncOnAppend = syncOnAppend;
        try {
            if (appendPos == 0L) {
                writeHeader(channel);
            } else {
                channel.position(appendPos);
            }
            this.nextLsn = nextLsn;
            this.flushedLsn = nextLsn - 1L;
        } catch (Throwable t) {
            failStop(t);
            throw t;
        }
    }

    static WalWriter attachRecovered(FileChannel channel, FileLock lock, long nextLsn, long appendPos, boolean syncOnAppend)
        throws IOException {
        return new WalWriter(channel, lock, nextLsn, appendPos, syncOnAppend);
    }

    public long appendUpsert(long pointId, float[] vector) throws IOException {
        ensureUsable();
        validateVector(vector);
        int bodyLen = UPSERT_HEADER_BYTES + vector.length * Float.BYTES;
        byte[] frame = new byte[8 + bodyLen];
        ByteBuffer buf = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(bodyLen);
        buf.putLong(nextLsn);
        buf.put(TYPE_UPSERT);
        buf.putLong(pointId);
        buf.putInt(vector.length);
        for (float v : vector) {
            buf.putFloat(v);
        }
        buf.putInt(crc32(frame, 0, 4 + bodyLen));
        return writeFrame(buf);
    }

    public long appendDelete(long pointId) throws IOException {
        ensureUsable();
        byte[] frame = new byte[8 + DELETE_BODY_BYTES];
        ByteBuffer buf = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(DELETE_BODY_BYTES);
        buf.putLong(nextLsn);
        buf.put(TYPE_DELETE);
        buf.putLong(pointId);
        buf.putInt(crc32(frame, 0, 4 + DELETE_BODY_BYTES));
        return writeFrame(buf);
    }

    public void sync() throws IOException {
        ensureUsable();
        try {
            channel.force(true);
            flushedLsn = nextLsn - 1L;
        } catch (IOException | RuntimeException e) {
            failStop(e);
            throw e;
        }
    }

    public long nextLsn() {
        return nextLsn;
    }

    public long flushedLsn() {
        return flushedLsn;
    }

    public boolean isFailed() {
        return failed;
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } finally {
            channel.close();
        }
    }

    private long writeFrame(ByteBuffer buf) throws IOException {
        buf.rewind();
        try {
            writeFully(channel, buf);
            if (syncOnAppend) {
                channel.force(true);
                flushedLsn = nextLsn;
            }
            long assigned = nextLsn;
            nextLsn++;
            return assigned;
        } catch (IOException | RuntimeException e) {
            failStop(e);
            throw e;
        }
    }

    private void failStop(Throwable cause) {
        failed = true;
        try {
            close();
        } catch (Throwable closeErr) {
            cause.addSuppressed(closeErr);
        }
    }

    private void ensureUsable() {
        if (failed) {
            throw new IllegalStateException("WalWriter is in failed state");
        }
        if (closed) {
            throw new IllegalStateException("WalWriter is closed");
        }
    }

    private static void validateVector(float[] vector) {
        if (vector == null) {
            throw new IllegalArgumentException("Vector must not be null");
        }
        if (vector.length < 1 || vector.length > MAX_DIM) {
            throw new IllegalArgumentException("Vector dimension out of range [1, " + MAX_DIM + "]: " + vector.length);
        }
        for (float v : vector) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException("Vector contains non-finite value: " + v);
            }
        }
    }

    private static FileChannel openChannel(Path path) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("Path must not be null");
        }
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    static FileLock acquireLock(FileChannel ch) throws IOException {
        try {
            FileLock acquired = ch.tryLock();
            if (acquired == null) {
                throw new IOException("WAL file is already locked by another writer");
            }
            return acquired;
        } catch (OverlappingFileLockException e) {
            throw new IOException("WAL file is already locked in this JVM", e);
        }
    }

    private static void writeHeader(FileChannel ch) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(MAGIC);
        hdr.putInt(VERSION);
        hdr.flip();
        ch.position(0L);
        writeFully(ch, hdr);
        ch.force(true);
    }

    public static void writeFully(FileChannel ch, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            int n = ch.write(buf);
            if (n <= 0) {
                throw new IOException("Short WAL write stalled with remaining=" + buf.remaining());
            }
        }
    }

    /** Best-effort directory fsync for POSIX renames/deletes; Windows denies directory handles. */
    public static void fsyncDir(Path dir) throws IOException {
        Path target = dir == null ? Path.of(".") : dir;
        try (FileChannel ch = FileChannel.open(target, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (AccessDeniedException | UnsupportedOperationException ignored) {
            // Windows rejects directory handles; POSIX filesystems honor directory force(true).
        }
    }

    /** Deletes {@code path} best-effort, attaching any deletion error as suppressed on {@code cause}. */
    public static void deleteQuietly(Path path, Throwable cause) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (Throwable e) {
                cause.addSuppressed(e);
            }
        }
    }

    static int crc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    static void closeChannelQuietly(FileChannel ch, Throwable cause) {
        try {
            ch.close();
        } catch (Throwable closeErr) {
            cause.addSuppressed(closeErr);
        }
    }
}
