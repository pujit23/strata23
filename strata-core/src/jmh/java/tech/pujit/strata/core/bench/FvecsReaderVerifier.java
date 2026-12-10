package tech.pujit.strata.core.bench;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Self-contained validation checks for {@link FvecsReader} (runs inside {@code src/jmh} without Gradle edits).
 */
public final class FvecsReaderVerifier {

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("strata-fvecs-verify");
        try {
            Path validF = writeRaw(dir.resolve("valid.fvecs"), new int[]{3, 3}, new int[][]{
                {bits(1.5f), bits(-2.0f), bits(3.25f)}, {bits(4.0f), bits(5.0f), bits(6.0f)}});
            float[][] read = FvecsReader.readFloatVectors(validF, 2);
            if (read.length != 2 || read[0][0] != 1.5f || read[1][2] != 6.0f) throw new AssertionError("valid fvecs");
            int[] acc = {0};
            if (FvecsReader.streamFloatVectors(validF, 2, (v, idx) -> acc[0] += (int) v[0] + idx) != 3 || acc[0] != 6) {
                throw new AssertionError("stream fvecs");
            }
            Path validI = writeRaw(dir.resolve("valid.ivecs"), new int[]{2, 2}, new int[][]{{10, 20}, {30, 40}});
            int[][] gt = FvecsReader.readIntVectors(validI, 2);
            if (gt[0][1] != 20 || gt[1][0] != 30) throw new AssertionError("valid ivecs");

            Path empty = Files.write(dir.resolve("empty.fvecs"), new byte[0]);
            expectThrows(() -> FvecsReader.readFloatVectors(empty, 1), "empty");
            expectThrows(() -> FvecsReader.readFloatVectors(validF, 3), "exceed count");
            expectThrows(() -> FvecsReader.readFloatVectors(validF, 0), "zero count");
            expectThrows(() -> FvecsReader.readFloatVectors(validF, -1), "negative float count");
            expectThrows(() -> FvecsReader.readIntVectors(validI, -1), "negative int count");
            Path badDim = writeRaw(dir.resolve("bad_dim.fvecs"), new int[]{0}, new int[][]{{}});
            expectThrows(() -> FvecsReader.readFloatVectors(badDim, 1), "zero dim");
            Path trunc = Files.write(dir.resolve("trunc.fvecs"), new byte[]{3, 0, 0, 0, 1, 2, 3, 4});
            expectThrows(() -> FvecsReader.readFloatVectors(trunc, 1), "truncated");
            Path mismatch = writeRaw(dir.resolve("mismatch.ivecs"), new int[]{3, 4}, new int[][]{{1, 2, 3}, {4, 5, 6}});
            expectThrows(() -> FvecsReader.readIntVectors(mismatch, 2), "dim mismatch");
            Path nanVec = writeRaw(dir.resolve("nan.fvecs"), new int[]{2}, new int[][]{{bits(1.0f), bits(Float.NaN)}});
            expectThrows(() -> FvecsReader.readFloatVectors(nanVec, 1), "NaN float");
            System.out.println("[FVECS-VERIFY] All 12 reader validation checks passed.");
        } finally {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) Files.deleteIfExists(p);
            }
            Files.deleteIfExists(dir);
        }
    }

    private static int bits(float v) { return Float.floatToRawIntBits(v); }

    private static Path writeRaw(Path path, int[] dims, int[][] rows) throws Exception {
        int bytes = 0;
        for (int[] r : rows) bytes += 4 + r.length * 4;
        ByteBuffer bb = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < rows.length; i++) {
            bb.putInt(dims[i]);
            for (int v : rows[i]) bb.putInt(v);
        }
        return Files.write(path, bb.array());
    }

    private static void expectThrows(RunnableThrows op, String label) {
        try { op.run(); } catch (Exception expected) { return; }
        throw new AssertionError("Expected exception for: " + label);
    }

    @FunctionalInterface
    private interface RunnableThrows { void run() throws Exception; }
}
