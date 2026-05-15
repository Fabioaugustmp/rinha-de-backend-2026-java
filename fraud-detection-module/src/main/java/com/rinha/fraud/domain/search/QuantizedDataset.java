package com.rinha.fraud.domain.search;

/**
 * Immutable value holder for quantized vectors and fraud labels.
 *
 * Memory layout:
 *   vectors[i*DIMS .. i*DIMS+DIMS-1] = int8-quantized float[14] for entry i
 *   labels[i] = LEGIT (0) or FRAUD (1)
 *
 * Thread-safe: read-only after construction.
 */
public final class QuantizedDataset {

    public static final int  DIMS  = 14;
    public static final byte LEGIT = 0;
    public static final byte FRAUD = 1;

    private final byte[] vectors;   // [size * DIMS]
    private final byte[] labels;    // [size]
    private final int    size;

    public QuantizedDataset(byte[] vectors, byte[] labels, int size) {
        this.vectors = vectors;
        this.labels  = labels;
        this.size    = size;
    }

    /** Raw vector array — for index builder use only, not hot query path. */
    public byte[] rawVectors() { return vectors; }

    /** Raw label array — for index builder use only. */
    public byte[] rawLabels() { return labels; }

    /** Returns the byte offset for vector i: i * DIMS. */
    public int vectorOffset(int i) { return i * DIMS; }

    /** Number of entries in the dataset. */
    public int size() { return size; }

    /** Returns true if entry i is labeled as fraud. */
    public boolean isFraud(int i) { return labels[i] == FRAUD; }
}
