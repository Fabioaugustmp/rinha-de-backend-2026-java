package com.rinha.fraud.domain.search;

import com.rinha.fraud.infra.dataset.VectorQuantizer;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class DistanceCalculatorTest {

    private static final int DIMS = 14;
    private static final float SIMD_TOLERANCE = 1e-5f;

    // -----------------------------------------------------------------------
    // floatDistSq — SPEC-04 Section 12
    // -----------------------------------------------------------------------

    @Test
    void floatDistSqBothZeroIsZero() {
        float[] q = new float[DIMS];
        float[] c = new float[DIMS];
        assertEquals(0.0f, DistanceCalculator.floatDistSq(q, c, 0), 0.0f);
    }

    @Test
    void floatDistSqDiffInFirstDimIsOne() {
        float[] q = new float[DIMS];
        float[] c = new float[DIMS];
        q[0] = 1.0f;
        assertEquals(1.0f, DistanceCalculator.floatDistSq(q, c, 0), SIMD_TOLERANCE);
    }

    @Test
    void floatDistSqDiffInLastDimIsOne() {
        float[] q = new float[DIMS];
        float[] c = new float[DIMS];
        q[13] = 1.0f;                  // dimension 13 is in the scalar tail (d >= 8)
        assertEquals(1.0f, DistanceCalculator.floatDistSq(q, c, 0), SIMD_TOLERANCE);
    }

    @Test
    void floatDistSqWithCentroidOffset() {
        float[] centroids = new float[DIMS * 3];   // 3 centroids
        int base = DIMS;                           // centroid 1
        centroids[base + 0] = 1.0f;
        float[] q = new float[DIMS];
        // q is all zeros; centroid 1 has 1.0 at dim 0 → dist² = 1
        assertEquals(1.0f, DistanceCalculator.floatDistSq(q, centroids, base), SIMD_TOLERANCE);
    }

    @Test
    void simdMatchesScalarFor100RandomPairs() {
        Random rng = new Random(42L);
        for (int t = 0; t < 100; t++) {
            float[] q = randomFloatVec(rng);
            float[] c = new float[DIMS * 2];   // two centroid slots, use index 1
            for (int d = 0; d < DIMS; d++) c[DIMS + d] = rng.nextFloat();

            float simd   = DistanceCalculator.floatDistSq(q, c, DIMS);
            float scalar = scalarFloatDistSq(q, c, DIMS);

            assertEquals(scalar, simd, SIMD_TOLERANCE,
                "SIMD != scalar at trial " + t);
        }
    }

    // -----------------------------------------------------------------------
    // int8DistSq — SPEC-04 Section 12
    // -----------------------------------------------------------------------

    @Test
    void int8DistSqBothSentinelsContributeZero() {
        byte[] q = new byte[DIMS];
        byte[] r = new byte[DIMS];
        // put sentinels at dims 5 and 6 (typical for last_transaction == null)
        q[5] = VectorQuantizer.SENTINEL_BYTE;
        r[5] = VectorQuantizer.SENTINEL_BYTE;
        q[6] = VectorQuantizer.SENTINEL_BYTE;
        r[6] = VectorQuantizer.SENTINEL_BYTE;
        assertEquals(0, DistanceCalculator.int8DistSq(q, r, 0));
    }

    @Test
    void int8DistSqOneSentinelContributes16129() {
        byte[] q = new byte[DIMS];
        byte[] r = new byte[DIMS];
        q[5] = VectorQuantizer.SENTINEL_BYTE;   // query has sentinel, ref does not
        r[5] = 64;
        int dist = DistanceCalculator.int8DistSq(q, r, 0);
        assertEquals(16129, dist);              // 127² penalty
    }

    @Test
    void int8DistSqIdenticalNonSentinelIsZero() {
        byte[] q = {10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 127, 0};
        byte[] r = q.clone();
        assertEquals(0, DistanceCalculator.int8DistSq(q, r, 0));
    }

    @Test
    void int8DistSqKnownValues() {
        // q[0]=0, r[0]=127 → diff = 127 → 127² = 16129
        byte[] q = new byte[DIMS];
        byte[] r = new byte[DIMS];
        r[0] = 127;
        assertEquals(16129, DistanceCalculator.int8DistSq(q, r, 0));
    }

    @Test
    void int8DistSqWithRefBaseOffset() {
        byte[] q   = new byte[DIMS];
        byte[] refs = new byte[DIMS * 3];   // three ref slots
        int base = DIMS;
        refs[base + 0] = 10;               // ref[1], dim 0 = 10
        // q[0] = 0, refs[base+0] = 10 → diff = 10 → 100
        assertEquals(100, DistanceCalculator.int8DistSq(q, refs, base));
    }

    // -----------------------------------------------------------------------
    // partialArgSort
    // -----------------------------------------------------------------------

    @Test
    void partialArgSortReturnsSmallestIndices() {
        float[] arr = {5f, 1f, 3f, 0f, 2f, 4f};
        int[] result = DistanceCalculator.partialArgSort(arr, 3);
        assertArrayEquals(new int[]{3, 1, 4}, result);
    }

    @Test
    void partialArgSortSingleElement() {
        float[] arr = {7f, 2f, 9f};
        int[] result = DistanceCalculator.partialArgSort(arr, 1);
        assertEquals(1, result[0]);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static float[] randomFloatVec(Random rng) {
        float[] v = new float[DIMS];
        for (int i = 0; i < DIMS; i++) v[i] = rng.nextFloat();
        return v;
    }

    /** Reference scalar implementation for SIMD verification. */
    private static float scalarFloatDistSq(float[] q, float[] c, int base) {
        float sum = 0f;
        for (int d = 0; d < DIMS; d++) {
            float diff = q[d] - c[base + d];
            sum += diff * diff;
        }
        return sum;
    }
}
