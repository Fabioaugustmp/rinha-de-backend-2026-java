package com.rinha.fraud.domain.vectorization;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NormalizationConfigTest {

    @Test
    void loadsAllFieldsFromClasspath() {
        NormalizationConfig config = NormalizationConfig.fromClasspath("normalization.json");

        assertEquals(10000f, config.maxAmount(),            0.001f);
        assertEquals(12f,    config.maxInstallments(),      0.001f);
        assertEquals(10f,    config.amountVsAvgRatio(),     0.001f);
        assertEquals(1440f,  config.maxMinutes(),           0.001f);
        assertEquals(1000f,  config.maxKm(),                0.001f);
        assertEquals(20f,    config.maxTxCount24h(),        0.001f);
        assertEquals(10000f, config.maxMerchantAvgAmount(), 0.001f);
    }

    @Test
    void throwsWhenResourceNotFound() {
        assertThrows(IllegalStateException.class,
            () -> NormalizationConfig.fromClasspath("nonexistent.json"));
    }
}
