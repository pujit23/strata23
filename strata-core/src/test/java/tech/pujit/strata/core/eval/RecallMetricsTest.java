package tech.pujit.strata.core.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.index.SearchResult;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class RecallMetricsTest {

    @Test
    @DisplayName("Perfect overlap returns 1.0")
    void testPerfectRecall() {
        List<SearchResult> expected = List.of(
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.2f),
            new SearchResult(3L, 0.3f)
        );
        List<SearchResult> actual = List.of(
            new SearchResult(3L, 0.3f),
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.2f)
        );
        assertThat(RecallMetrics.recallAtK(expected, actual, 3)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Disjoint results return 0.0")
    void testZeroRecall() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.1f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(3L, 0.1f), new SearchResult(4L, 0.2f));
        assertThat(RecallMetrics.recallAtK(expected, actual, 2)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("Partial overlap returns exact fraction of expected top-k")
    void testPartialRecall() {
        List<SearchResult> expected = List.of(
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.2f),
            new SearchResult(3L, 0.3f),
            new SearchResult(4L, 0.4f)
        );
        List<SearchResult> actual = List.of(
            new SearchResult(2L, 0.2f),
            new SearchResult(9L, 0.3f),
            new SearchResult(4L, 0.4f),
            new SearchResult(10L, 0.5f)
        );
        assertThat(RecallMetrics.recallAtK(expected, actual, 4)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("k larger than either list clamps to available elements")
    void testKLargerThanLists() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.1f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(2L, 0.2f));
        assertThat(RecallMetrics.recallAtK(expected, actual, 10)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("Empty expected or empty actual returns 0.0")
    void testEmptyLists() {
        List<SearchResult> nonEmpty = List.of(new SearchResult(1L, 0.1f));
        assertThat(RecallMetrics.recallAtK(Collections.emptyList(), Collections.emptyList(), 5)).isEqualTo(0.0);
        assertThat(RecallMetrics.recallAtK(Collections.emptyList(), nonEmpty, 5)).isEqualTo(0.0);
        assertThat(RecallMetrics.recallAtK(nonEmpty, Collections.emptyList(), 5)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("Duplicate IDs in actual do not inflate recall above 1.0")
    void testDuplicateIdsInActual() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.1f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(1L, 0.1f), new SearchResult(1L, 0.1f));
        assertThat(RecallMetrics.recallAtK(expected, actual, 2)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("Invalid k or null lists throw IllegalArgumentException")
    void testInvalidInputs() {
        List<SearchResult> list = List.of(new SearchResult(1L, 0.1f));
        assertThatThrownBy(() -> RecallMetrics.recallAtK(list, list, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtK(list, list, -3))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtK(null, list, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtK(list, null, 1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Tie-aware recall credits score ties at expected k-th boundary within metric tolerance")
    void testTieAwareExactAndBoundaryTies() {
        List<SearchResult> expected = List.of(
            new SearchResult(1L, 0.25f),
            new SearchResult(2L, 1.0f),
            new SearchResult(3L, 1.0f)
        );
        // Orthogonal equidistant neighbors: actual selects IDs 10 and 11 at score 1.0f + tiny FP noise
        List<SearchResult> actual = List.of(
            new SearchResult(1L, 0.25f),
            new SearchResult(10L, 1.00005f),
            new SearchResult(11L, 0.99995f)
        );
        // Euclidean metric tolerance: 1e-4 * max(1.0, |kthScore|) = 1e-4
        double euclideanTol = 1e-4 * Math.max(1.0, Math.abs(expected.get(2).score()));
        assertThat(RecallMetrics.recallAtK(expected, actual, 3)).isCloseTo(1.0 / 3.0, within(1e-12));
        assertThat(RecallMetrics.recallAtKTieAware(expected, actual, 3, euclideanTol)).isEqualTo(1.0);
        assertThat(RecallMetrics.recallAtKTieAware(List.of(new SearchResult(1L, 0.5f)), List.of(new SearchResult(2L, 0.5f)), 1, 1e-4))
            .isEqualTo(1.0);
    }

    @Test
    @DisplayName("Tie-aware recall rejects scores outside tolerance or non-boundary misses")
    void testTieAwareRejectsNonEquivalentAndOutOfTolerance() {
        List<SearchResult> expected = List.of(
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.5f)
        );
        double tol = 1e-4 * Math.max(1.0, Math.abs(expected.get(1).score()));

        // Score 0.5005 exceeds kthScore (0.5) + tol (1e-4)
        List<SearchResult> outsideTol = List.of(new SearchResult(1L, 0.1f), new SearchResult(9L, 0.5005f));
        assertThat(RecallMetrics.recallAtKTieAware(expected, outsideTol, 2, tol)).isEqualTo(0.5);

        // Score 0.2f is NOT equivalent to the kth boundary (0.5f), even though numerically smaller
        List<SearchResult> nonBoundary = List.of(new SearchResult(1L, 0.1f), new SearchResult(9L, 0.2f));
        assertThat(RecallMetrics.recallAtKTieAware(expected, nonBoundary, 2, tol)).isEqualTo(0.5);

        // Two boundary-score hits cannot substitute for missed closer ID 1 (only 1 tie slot at kth=0.5f)
        List<SearchResult> twoTiesForOneSlot = List.of(new SearchResult(9L, 0.5f), new SearchResult(10L, 0.5f));
        assertThat(RecallMetrics.recallAtKTieAware(expected, twoTiesForOneSlot, 2, tol)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("Tie-aware recall avoids duplicate-ID inflation and handles dot-product cancellation tolerance")
    void testTieAwareDuplicateActualIdsAndDotProductTolerance() {
        List<SearchResult> dotExpected = List.of(
            new SearchResult(1L, -2.0f),
            new SearchResult(2L, 0.01f),
            new SearchResult(3L, 0.01f)
        );
        // Dot-product metric bound: max(1e-4 * max(1, |kthScore|), 8 * 2^-24 * sum(|q_i * d_i|))
        double absDotSum = 10_000.0;
        double dotTol = Math.max(
            1e-4 * Math.max(1.0, Math.abs(dotExpected.get(2).score())),
            8.0 * Math.scalb(1.0, -24) * absDotSum
        ); // ~0.00477
        List<SearchResult> dupActual = List.of(
            new SearchResult(1L, -2.0f),
            new SearchResult(9L, 0.013f),
            new SearchResult(9L, 0.013f) // duplicate ID must not count twice
        );
        assertThat(RecallMetrics.recallAtKTieAware(dotExpected, dupActual, 3, dotTol))
            .isCloseTo(2.0 / 3.0, within(1e-12));
    }

    @Test
    @DisplayName("Tie-aware recall clamps k > size, returns 0 on empty lists, and rejects invalid arguments")
    void testTieAwareEdgeCasesAndValidation() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.2f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(3L, 0.2f));
        assertThat(RecallMetrics.recallAtKTieAware(expected, actual, 10, 0.0)).isEqualTo(0.5);
        assertThat(RecallMetrics.recallAtKTieAware(Collections.emptyList(), Collections.emptyList(), 2, 1e-4)).isEqualTo(0.0);
        assertThat(RecallMetrics.recallAtKTieAware(Collections.emptyList(), actual, 2, 1e-4)).isEqualTo(0.0);
        assertThat(RecallMetrics.recallAtKTieAware(expected, Collections.emptyList(), 2, 1e-4)).isEqualTo(0.0);

        assertThatThrownBy(() -> RecallMetrics.recallAtKTieAware(expected, actual, 2, -1e-6))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtKTieAware(expected, actual, 2, Double.NaN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtKTieAware(expected, actual, 2, Double.POSITIVE_INFINITY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtKTieAware(expected, actual, 0, 1e-4))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtKTieAware(null, actual, 2, 1e-4))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtKTieAware(expected, null, 2, 1e-4))
            .isInstanceOf(IllegalArgumentException.class);
    }
}

