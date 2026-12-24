package tech.pujit.strata.storage.wal;

import tech.pujit.strata.core.distance.DistanceFunction;

import java.nio.file.Path;
import java.util.Random;

/**
 * Helper child process entrypoint used by {@link WalCrashTest} for C4 process-kill
 * and C6 cross-JVM single-writer lock verification.
 */
public final class WalCrashChildMain {

    private WalCrashChildMain() {
    }

    public static void main(String[] args) throws Exception {
        Path walPath = Path.of(args[0]);
        int dim = Integer.parseInt(args[1]);
        boolean syncOnAppend = Boolean.parseBoolean(args[2]);
        long sleepMs = args.length > 3 ? Long.parseLong(args[3]) : 2L;
        int maxOps = args.length > 4 ? Integer.parseInt(args[4]) : 2000;

        Random rng = new Random(90210L);
        try (DurableFlatIndex idx = DurableFlatIndex.open(walPath, dim, DistanceFunction.EUCLIDEAN, syncOnAppend)) {
            System.out.println("READY");
            System.out.flush();
            for (int step = 1; step <= maxOps; step++) {
                long pointId = step % 23; // coprime to delete cadence 5 so deletes hit live IDs
                if (step % 5 != 0) {
                    float[] vec = deterministicVector(dim, rng);
                    idx.add(pointId, vec);
                } else {
                    idx.delete(pointId);
                }
                // Print ACK strictly after append+apply returns (never before)
                System.out.println("ACK:" + step);
                System.out.flush();
                if (sleepMs > 0L) {
                    Thread.sleep(sleepMs);
                }
            }
        }
    }

    static float[] deterministicVector(int dim, Random rng) {
        float[] vec = new float[dim];
        for (int i = 0; i < dim; i++) {
            vec[i] = rng.nextFloat() * 10.0f - 5.0f;
        }
        return vec;
    }
}
