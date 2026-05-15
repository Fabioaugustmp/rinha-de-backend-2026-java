package com.rinha.fraud.infra.dataset;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class VectorQuantizerTest {

    // --- SPEC-02 Section 10 acceptance criteria ---

    @Test
    void quantizeZeroReturnsZero() {
        assertEquals(0, VectorQuantizer.quantize(0.0f));
    }

    @Test
    void quantizeOneReturns127() {
        assertEquals(127, VectorQuantizer.quantize(1.0f));
    }

    @Test
    void quantizeSentinelReturnsMinusOneTwentyEight() {
        assertEquals(-128, VectorQuantizer.quantize(-1.0f));
        assertEquals(VectorQuantizer.SENTINEL_BYTE, VectorQuantizer.quantize(-1.0f));
    }

    @Test
    void quantizeHalfReturns64() {
        // Math.round(0.5f * 127) = Math.round(63.5) = 64
        assertEquals(64, VectorQuantizer.quantize(0.5f));
    }

    @Test
    void roundTripErrorBelowThresholdFor1000RandomValues() {
        Random rng = new Random(42L);
        for (int i = 0; i < 1000; i++) {
            float f = rng.nextFloat();   // uniform in [0, 1)
            byte encoded = VectorQuantizer.quantize(f);
            float decoded = VectorQuantizer.dequantize(encoded);
            assertTrue(Math.abs(decoded - f) <= 0.004f,
                "Round-trip error %.6f for input %.6f".formatted(Math.abs(decoded - f), f));
        }
    }

    @Test
    void quantizeNeverReturnsSentinelForNonNegativeInputs() {
        Random rng = new Random(0L);
        for (int i = 0; i < 1000; i++) {
            float f = rng.nextFloat();   // [0, 1)
            byte encoded = VectorQuantizer.quantize(f);
            assertNotEquals(VectorQuantizer.SENTINEL_BYTE, encoded,
                "quantize(%f) must not return -128".formatted(f));
        }
        // Edge: quantize(1.0f) must also not be sentinel
        assertNotEquals(VectorQuantizer.SENTINEL_BYTE, VectorQuantizer.quantize(1.0f));
    }

    @Test
    void dequantizeSentinelReturnsMinusOne() {
        assertEquals(-1.0f, VectorQuantizer.dequantize(VectorQuantizer.SENTINEL_BYTE), 0.0f);
    }

    @Test
    void quantizeVectorProcessesAllElements() {
        float[] input = {0.0f, 0.5f, 1.0f, -1.0f, 0.25f};
        byte[]  result = VectorQuantizer.quantizeVector(input);

        assertEquals(5, result.length);
        assertEquals(0,    result[0]);
        assertEquals(64,   result[1]);
        assertEquals(127,  result[2]);
        assertEquals(-128, result[3]);
        // 0.25 * 127 = 31.75 → round = 32
        assertEquals(32,   result[4]);
    }

    @Test
    void quantizeClampsBelowZeroToZero() {
        // values slightly below zero (float rounding artefacts) must clamp to 0
        assertEquals(0, VectorQuantizer.quantize(-0.0001f));
        assertEquals(0, VectorQuantizer.quantize(Float.NEGATIVE_INFINITY));
    }

    @Test
    void quantizeClampsAboveOneToMaxNonSentinel() {
        // values slightly above 1.0 (float rounding artefacts) must clamp to 127
        assertEquals(127, VectorQuantizer.quantize(1.0001f));
        assertEquals(127, VectorQuantizer.quantize(Float.POSITIVE_INFINITY));
    }
}
