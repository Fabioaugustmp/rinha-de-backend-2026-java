package com.rinha.fraud.domain.search;

/**
 * Contract for approximate k-nearest-neighbor index implementations.
 */
public interface VectorIndex {

    /**
     * Build the index from the provided dataset.
     * Blocking; called once at startup before the readiness gate opens.
     *
     * @param dataset the fully loaded quantized dataset
     */
    void build(QuantizedDataset dataset);

    /**
     * Find the k nearest neighbors of the query vector.
     *
     * @param query byte[DIMS] quantized query vector
     * @param k     number of neighbors (5 in production)
     * @return int[] dataset indices, length == k, nearest-first order
     */
    int[] query(byte[] query, int k);

    /** True only after {@link #build(QuantizedDataset)} completes successfully. */
    boolean isReady();
}
