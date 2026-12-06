package tech.pujit.strata.core.eval;

import tech.pujit.strata.core.index.SearchResult;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Evaluation metrics for comparing approximate nearest-neighbor results against an exact oracle.
 */
public final class RecallMetrics {

    private RecallMetrics() {
    }

    /**
     * Computes Recall@K: fraction of unique expected top-k IDs present in actual top-k results.
     */
    public static double recallAtK(List<SearchResult> expected, List<SearchResult> actual, int k) {
        if (expected == null || actual == null) {
            throw new IllegalArgumentException("Result lists must not be null");
        }
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive: " + k);
        }
        if (expected.isEmpty() || actual.isEmpty()) {
            return 0.0;
        }

        int expectedLimit = Math.min(k, expected.size());
        Set<Long> expectedIds = new HashSet<>(expectedLimit);
        for (int i = 0; i < expectedLimit; i++) {
            expectedIds.add(expected.get(i).pointId());
        }

        int actualLimit = Math.min(k, actual.size());
        Set<Long> actualIds = new HashSet<>(actualLimit);
        for (int i = 0; i < actualLimit; i++) {
            actualIds.add(actual.get(i).pointId());
        }

        int hits = 0;
        for (long id : expectedIds) {
            if (actualIds.contains(id)) {
                hits++;
            }
        }
        return (double) hits / expectedIds.size();
    }
}

