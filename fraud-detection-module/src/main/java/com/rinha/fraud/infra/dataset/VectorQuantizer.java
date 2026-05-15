package com.rinha.fraud.infra.dataset;

/**
 * Stateless utility for float32 ↔ int8 conversion.
 *
 * Encoding scheme (SPEC-01 / SPEC-02):
 *  - Sentinel value -1.0f encodes to SENTINEL_BYTE (-128)
 *  - Values in [0.0, 1.0] encode to [0, 127] via round(value * 127)
 *  - quantize() never returns -128 for non-sentinel inputs
 */
public final class VectorQuantizer {

    public static final byte  SENTINEL_BYTE = Byte.MIN_VALUE;   // -128
    public static final float SCALE         = 127.0f;
    public static final float SCALE_INV     = 1.0f / 127.0f;

    private VectorQuantizer() {}

    /**
     * Encode a float in {-1.0} ∪ [0.0, 1.0] to int8.
     *
     * @param value float scalar (sentinel -1.0f, or clamped [0.0, 1.0])
     * @return int8 encoding: -128 for sentinel, [0, 127] otherwise
     */
    public static byte quantize(float value) {
        if (value == -1.0f) return SENTINEL_BYTE;
        // Clamp defensively: float arithmetic may produce values slightly outside [0, 1]
        float clamped = Math.max(0.0f, Math.min(1.0f, value));
        return (byte) Math.round(clamped * SCALE);
    }

    /**
     * Decode int8 back to float in {-1.0} ∪ [0.0, 1.0].
     *
     * @param value int8 encoded byte
     * @return -1.0f for sentinel, value in [0.0, 1.0] otherwise
     */
    public static float dequantize(byte value) {
        if (value == SENTINEL_BYTE) return -1.0f;
        // Treat as unsigned [0, 127]; sentinel is the only negative value used
        return (value & 0xFF) * SCALE_INV;
    }

    /**
     * Quantize a full float[14] query vector into a new byte[14].
     *
     * @param floatVec source float vector (length must be DIMS=14)
     * @return new byte[] with quantized values
     */
    public static byte[] quantizeVector(float[] floatVec) {
        byte[] result = new byte[floatVec.length];
        for (int i = 0; i < floatVec.length; i++) {
            result[i] = quantize(floatVec[i]);
        }
        return result;
    }
}
