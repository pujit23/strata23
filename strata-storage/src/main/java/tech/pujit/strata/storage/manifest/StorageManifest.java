package tech.pujit.strata.storage.manifest;

import tech.pujit.strata.storage.wal.WalWriter;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Atomic binary collection manifest tracking committed segments, checkpoint LSN, and active WAL.
 */
public record StorageManifest(
    long generation,
    long checkpointLsn,
    List<SegmentEntry> segments,
    String activeWalFile,
    long activeWalFirstLsn
) {

    public static final int MAGIC = 0x464E414D; // "MANF" LE
    public static final int VERSION = 1;
    public static final String FILE_NAME = "MANIFEST";
    private static final int FIXED_HEADER_BYTES = 32;
    private static final int MIN_FILE_BYTES = FIXED_HEADER_BYTES + 4 + 8 + 4;
    private static final int MIN_ENTRY_BYTES = 4 + 14 + 8 + 4;
    private static final int MAX_NAME_BYTES = 256;
    private static final Pattern SEG_PATTERN = Pattern.compile("\\Aseg-\\d{6}\\.seg\\z");
    private static final Pattern WAL_PATTERN = Pattern.compile("\\Awal-\\d{6}\\.log\\z");

    public record SegmentEntry(String fileName, long fileSize, int crc32) {
        public SegmentEntry {
            validateName(fileName, SEG_PATTERN, "segment");
            if (fileSize < 68L) {
                throw new IllegalArgumentException("Segment fileSize too small: " + fileSize);
            }
        }
    }

    public StorageManifest {
        if (generation < 0L || checkpointLsn < 0L || checkpointLsn == Long.MAX_VALUE || segments == null) {
            throw new IllegalArgumentException("Invalid generation, checkpointLsn, or segments list");
        }
        validateName(activeWalFile, WAL_PATTERN, "WAL");
        if (activeWalFirstLsn != checkpointLsn + 1L) {
            throw new IllegalArgumentException("activeWalFirstLsn must equal checkpointLsn + 1");
        }
        Set<String> seen = new HashSet<>();
        for (SegmentEntry entry : segments) {
            if (entry == null || !seen.add(entry.fileName())) {
                throw new IllegalArgumentException("Null or duplicate segment entry: " + entry);
            }
        }
        segments = List.copyOf(segments);
    }

    public byte[] encode() {
        byte[][] segNames = new byte[segments.size()][];
        int totalBytes = FIXED_HEADER_BYTES + 8 + 4;
        for (int i = 0; i < segments.size(); i++) {
            segNames[i] = segments.get(i).fileName().getBytes(StandardCharsets.UTF_8);
            totalBytes += 4 + segNames[i].length + 8 + 4;
        }
        byte[] walBytes = activeWalFile.getBytes(StandardCharsets.UTF_8);
        totalBytes += 4 + walBytes.length;

        ByteBuffer buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(MAGIC).putInt(VERSION).putInt(0).putLong(generation).putLong(checkpointLsn).putInt(segments.size());
        for (int i = 0; i < segments.size(); i++) {
            SegmentEntry e = segments.get(i);
            buf.putInt(segNames[i].length).put(segNames[i]).putLong(e.fileSize()).putInt(e.crc32());
        }
        buf.putInt(walBytes.length).put(walBytes).putLong(activeWalFirstLsn);
        CRC32 crc = new CRC32();
        crc.update(buf.array(), 0, totalBytes - 4);
        buf.putInt((int) crc.getValue());
        return buf.array();
    }

    public static StorageManifest decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < MIN_FILE_BYTES) {
            throw new IOException("Truncated or null MANIFEST");
        }
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length - 4);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = buf.getInt();
        int ver = buf.getInt();
        int flags = buf.getInt();
        long gen = buf.getLong();
        long ckpt = buf.getLong();
        int segCount = buf.getInt();
        if (magic != MAGIC || ver != VERSION || flags != 0 || gen < 0L || ckpt < 0L || segCount < 0) {
            throw new IOException("Corrupt MANIFEST header");
        }
        long minRemaining = (long) segCount * MIN_ENTRY_BYTES + 4L + 14L + 8L + 4L;
        if (minRemaining > buf.remaining()) {
            throw new IOException("MANIFEST segmentCount exceeds remaining bytes: " + segCount);
        }
        List<SegmentEntry> list = new ArrayList<>(segCount);
        for (int i = 0; i < segCount; i++) {
            String name = readName(buf);
            if (buf.remaining() < 12 + 4 + 14 + 8 + 4) {
                throw new IOException("Truncated segment entry in MANIFEST");
            }
            list.add(createEntry(name, buf.getLong(), buf.getInt()));
        }
        String walFile = readName(buf);
        if (buf.remaining() != 12) {
            throw new IOException("Trailing or truncated MANIFEST payload");
        }
        long firstLsn = buf.getLong();
        int storedCrc = buf.getInt();
        if ((int) crc.getValue() != storedCrc) {
            throw new IOException("MANIFEST CRC32 mismatch");
        }
        try {
            return new StorageManifest(gen, ckpt, list, walFile, firstLsn);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid MANIFEST invariant: " + e.getMessage(), e);
        }
    }

    public static StorageManifest read(Path manifestPath) throws IOException {
        if (manifestPath == null || !Files.isRegularFile(manifestPath)) {
            throw new IOException("Missing MANIFEST: " + manifestPath);
        }
        return decode(Files.readAllBytes(manifestPath));
    }

    /** Atomically persists this manifest to {@code dir/MANIFEST} via tmp -> force(true) -> move + dir fsync. */
    public void writeAtomic(Path dir) throws IOException {
        if (dir == null) {
            throw new IllegalArgumentException("Directory must not be null");
        }
        Path tmp = dir.resolve(FILE_NAME + ".tmp");
        Path target = dir.resolve(FILE_NAME);
        byte[] payload = encode();
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                WalWriter.writeFully(ch, ByteBuffer.wrap(payload));
                ch.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            WalWriter.fsyncDir(dir);
        } catch (Throwable t) {
            WalWriter.deleteQuietly(tmp, t);
            throw t;
        }
    }

    private static SegmentEntry createEntry(String name, long fileSize, int crc32) throws IOException {
        try {
            return new SegmentEntry(name, fileSize, crc32);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid segment entry in MANIFEST: " + e.getMessage(), e);
        }
    }

    private static String readName(ByteBuffer buf) throws IOException {
        if (buf.remaining() < 4) {
            throw new IOException("Truncated filename length in MANIFEST");
        }
        int len = buf.getInt();
        if (len <= 0 || len > MAX_NAME_BYTES || len > buf.remaining()) {
            throw new IOException("Invalid filename byte length in MANIFEST: " + len);
        }
        byte[] raw = new byte[len];
        buf.get(raw);
        return new String(raw, StandardCharsets.UTF_8);
    }

    private static void validateName(String name, Pattern pattern, String label) {
        if (name == null || !pattern.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid " + label + " filename: " + name);
        }
    }
}
