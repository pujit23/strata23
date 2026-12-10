package tech.pujit.strata.core.bench;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.ObjIntConsumer;

/**
 * Validating streaming reader for little-endian {@code .fvecs} and {@code .ivecs} files.
 */
public final class FvecsReader {

    private FvecsReader() {
    }

    public static int streamFloatVectors(Path path, int maxRecords, ObjIntConsumer<float[]> consumer) throws IOException {
        if (consumer == null) throw new IllegalArgumentException("Consumer must not be null");
        return readRecords(path, maxRecords, true, consumer, null);
    }

    public static float[][] readFloatVectors(Path path, int maxRecords) throws IOException {
        if (maxRecords <= 0) throw new IllegalArgumentException("maxRecords must be positive: " + maxRecords);
        float[][] vectors = new float[maxRecords][];
        streamFloatVectors(path, maxRecords, (vec, idx) -> vectors[idx] = Arrays.copyOf(vec, vec.length));
        return vectors;
    }

    public static int[][] readIntVectors(Path path, int maxRecords) throws IOException {
        if (maxRecords <= 0) throw new IllegalArgumentException("maxRecords must be positive: " + maxRecords);
        int[][] out = new int[maxRecords][];
        readRecords(path, maxRecords, false, null, out);
        return out;
    }

    private static int readRecords(
        Path path, int maxRecords, boolean asFloat, ObjIntConsumer<float[]> fSink, int[][] iOut
    ) throws IOException {
        if (path == null || !Files.isRegularFile(path)) throw new IllegalArgumentException("Missing vector file: " + path);
        long fileSize = Files.size(path);
        if (fileSize < Integer.BYTES) throw new IllegalArgumentException("Empty/short vector file: " + path);
        byte[] dimBuf = new byte[Integer.BYTES];
        ByteBuffer dimBb = ByteBuffer.wrap(dimBuf).order(ByteOrder.LITTLE_ENDIAN);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(path), 1 << 20)) {
            readExact(in, dimBuf);
            int dim = dimBb.getInt();
            if (dim <= 0) throw new IllegalArgumentException("Invalid dim " + dim + " in " + path);
            long recBytes = Math.addExact((long) Integer.BYTES, Math.multiplyExact(4L, (long) dim));
            if (fileSize % recBytes != 0) {
                throw new IllegalArgumentException("Misaligned records in " + path + " (bytes=" + fileSize + ", recBytes=" + recBytes + ")");
            }
            long total = fileSize / recBytes;
            if (maxRecords <= 0 || maxRecords > total) {
                throw new IllegalArgumentException("Requested " + maxRecords + " records, file has " + total);
            }
            byte[] payload = new byte[Math.multiplyExact(dim, 4)];
            ByteBuffer payloadBb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            float[] vec = asFloat ? new float[dim] : null;
            for (int i = 0; i < maxRecords; i++) {
                if (i > 0) {
                    readExact(in, dimBuf);
                    dimBb.clear();
                    if (dimBb.getInt() != dim) throw new IllegalArgumentException("Inconsistent dim at record " + i);
                }
                readExact(in, payload);
                payloadBb.clear();
                if (asFloat) {
                    for (int d = 0; d < dim; d++) {
                        float v = payloadBb.getFloat();
                        if (!Float.isFinite(v)) throw new IllegalArgumentException("Non-finite float at record " + i + ", dim " + d);
                        vec[d] = v;
                    }
                    fSink.accept(vec, i);
                } else {
                    int[] row = new int[dim];
                    for (int d = 0; d < dim; d++) row[d] = payloadBb.getInt();
                    iOut[i] = row;
                }
            }
            return dim;
        }
    }

    private static void readExact(InputStream in, byte[] dst) throws IOException {
        for (int off = 0; off < dst.length; ) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) throw new EOFException("Unexpected EOF reading " + dst.length + " bytes (got " + off + ")");
            off += n;
        }
    }
}
