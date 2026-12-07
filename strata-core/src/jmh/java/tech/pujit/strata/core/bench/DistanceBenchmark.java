package tech.pujit.strata.core.bench;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.ScalarDistance;
import tech.pujit.strata.core.distance.VectorDistance;

import java.util.Random;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
public class DistanceBenchmark {

    private static final int VECTOR_POOL_SIZE = 64;

    @Param({"128", "768"})
    public int dimension;

    @Param({"EUCLIDEAN", "COSINE", "DOT_PRODUCT"})
    public DistanceFunction function;

    private float[][] left;
    private float[][] right;
    private int cursor;

    @Setup(Level.Trial)
    public void setup() {
        Random random = new Random(42L);
        left = new float[VECTOR_POOL_SIZE][dimension];
        right = new float[VECTOR_POOL_SIZE][dimension];
        for (int i = 0; i < VECTOR_POOL_SIZE; i++) {
            for (int d = 0; d < dimension; d++) {
                left[i][d] = random.nextFloat() * 2.0f - 1.0f;
                right[i][d] = random.nextFloat() * 2.0f - 1.0f;
            }
        }
        cursor = 0;
    }

    @Benchmark
    public float simdDistance() {
        int idx = cursor++ & (VECTOR_POOL_SIZE - 1);
        return VectorDistance.compute(function, left[idx], right[idx]);
    }

    @Benchmark
    public float scalarDistance() {
        int idx = cursor++ & (VECTOR_POOL_SIZE - 1);
        return ScalarDistance.compute(function, left[idx], right[idx]);
    }
}

