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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode({Mode.Throughput, Mode.AverageTime})
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(2)
public class FlatIndexSearchBenchmark {

    private static final int TOP_K = 10;
    private static final int QUERY_POOL_SIZE = 64;

    @Param({"128:10000", "128:100000", "768:10000"})
    public String scenario;

    private FlatIndex index;
    private float[][] queries;
    private int queryCursor;

    @Setup(Level.Trial)
    public void setup() {
        String[] parts = scenario.split(":");
        int dim = Integer.parseInt(parts[0]);
        int numPoints = Integer.parseInt(parts[1]);

        Random random = new Random(42L);
        index = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
        float[] buffer = new float[dim];
        for (int i = 0; i < numPoints; i++) {
            for (int d = 0; d < dim; d++) {
                buffer[d] = random.nextFloat() * 2.0f - 1.0f;
            }
            index.add(i, buffer);
        }

        queries = new float[QUERY_POOL_SIZE][dim];
        for (int q = 0; q < QUERY_POOL_SIZE; q++) {
            for (int d = 0; d < dim; d++) {
                queries[q][d] = random.nextFloat() * 2.0f - 1.0f;
            }
        }
        queryCursor = 0;
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (index != null) {
            index.close();
        }
    }

    @Benchmark
    public List<SearchResult> searchTop10() {
        int idx = queryCursor++ & (QUERY_POOL_SIZE - 1);
        return index.search(queries[idx], TOP_K);
    }
}

