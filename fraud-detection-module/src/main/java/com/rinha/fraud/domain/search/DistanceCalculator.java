package com.rinha.fraud.domain.search;

import com.rinha.fraud.infra.dataset.VectorQuantizer;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Stateless utility with all distance routines for the IVF index.
 *
 * <ul>
 *   <li>{@link #floatDistSq} — SIMD-accelerated float32 squared Euclidean (centroids scan)</li>
 *   <li>{@link #int8DistSq}  — scalar int8 squared Euclidean with sentinel handling (cluster search)</li>
 *   <li>{@link #partialArgSort} — selection of nprobe smallest values from K centroid distances</li>
 * </ul>
 */
public final class DistanceCalculator {

    /**
     * 256-bit AVX2 lane: 8 floats per register.
     * 14 dims = 8 (SIMD) + 6 (scalar tail).
     * Falls back to smaller lane automatically on non-AVX2 hosts.
     */
    public static final VectorSpecies<Float> FSPECIES = FloatVector.SPECIES_256;

    static final byte SENTINEL_BYTE = VectorQuantizer.SENTINEL_BYTE;   // -128
    private static final int MAX_DIST_SENTINEL = 127 * 127;            // 16129

    private DistanceCalculator() {}

    // -------------------------------------------------------------------------
    // Float squared distance (SIMD path — centroid scan)
    // -------------------------------------------------------------------------

    /**
     * Squared Euclidean distance between {@code query[0..DIMS)} and
     * {@code centroids[centroidBase..centroidBase+DIMS)}.
     *
     * DIMS must be 14; the first 8 dimensions use a 256-bit SIMD lane,
     * the remaining 6 are handled with scalar arithmetic.
     *
     * @param query        float[14] dequantized query vector
     * @param centroids    flat centroid array (K × DIMS layout)
     * @param centroidBase start index of the target centroid (= centroidIdx * DIMS)
     * @return squared Euclidean distance (float, no sqrt)
     */
    public static float floatDistSq(float[] query, float[] centroids, int centroidBase) {
        // First 8 dimensions via SIMD
        var vq = FloatVector.fromArray(FSPECIES, query,     0);
        var vc = FloatVector.fromArray(FSPECIES, centroids, centroidBase);
        var d  = vq.sub(vc);
        float sum = d.mul(d).reduceLanes(VectorOperators.ADD);

        // Scalar tail: dimensions 8-13
        for (int i = 8; i < 14; i++) {
            float diff = query[i] - centroids[centroidBase + i];
            sum += diff * diff;
        }
        return sum;
    }

    // -------------------------------------------------------------------------
    // Int8 squared distance (scalar path — cluster inner loop)
    // -------------------------------------------------------------------------

    /**
     * Squared Euclidean distance between {@code query[0..DIMS)} and
     * {@code refs[refBase..refBase+DIMS)} in int8 space.
     *
     * Sentinel handling (SPEC-04 Section 6.4):
     * <ul>
     *   <li>Both bytes == SENTINEL (-128): contribution = 0 (both unknown, no information)</li>
     *   <li>One byte == SENTINEL:          contribution = 127² = 16129 (maximum penalty)</li>
     *   <li>Otherwise: standard (unsigned(qa) - unsigned(qb))²</li>
     * </ul>
     *
     * @param query   byte[14] quantized query vector
     * @param refs    raw vector array from QuantizedDataset
     * @param refBase start index of the reference vector (= vectorIdx * DIMS)
     * @return non-negative squared distance
     */
    public static int int8DistSq(byte[] query, byte[] refs, int refBase) {
        int sum = 0;
        for (int d = 0; d < 14; d++) {
            byte qa = query[d];
            byte qb = refs[refBase + d];
            if (qa == SENTINEL_BYTE && qb == SENTINEL_BYTE) {
                // both dimensions unknown — no distance contribution
            } else if (qa == SENTINEL_BYTE || qb == SENTINEL_BYTE) {
                sum += MAX_DIST_SENTINEL;           // penalise missing dimension
            } else {
                int diff = (qa & 0xFF) - (qb & 0xFF);
                sum += diff * diff;
            }
        }
        return sum;
    }

    // -------------------------------------------------------------------------
    // Partial argsort (finds nprobe minimum indices in O(K * nprobe))
    // -------------------------------------------------------------------------

    /**
     * Returns the indices of the {@code nprobe} smallest values in {@code arr}.
     * Uses selection scan — acceptable for K=1024, nprobe=32 (32 768 ops).
     *
     * @param arr    centroid distances array, length K
     * @param nprobe number of smallest indices to return
     * @return int[nprobe] in ascending distance order
     */
    public static int[] partialArgSort(float[] arr, int nprobe) {
        int n = arr.length;
        int[] result = new int[nprobe];
        boolean[] used = new boolean[n];

        for (int i = 0; i < nprobe; i++) {
            float minVal = Float.MAX_VALUE;
            int   minIdx = 0;
            for (int j = 0; j < n; j++) {
                if (!used[j] && arr[j] < minVal) {
                    minVal = arr[j];
                    minIdx = j;
                }
            }
            result[i] = minIdx;
            used[minIdx] = true;
        }
        return result;
    }
}
