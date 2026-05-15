package com.rinha.fraud.domain.vectorization;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MccRiskTableTest {

    private static MccRiskTable table;

    @BeforeAll
    static void setUp() {
        table = MccRiskTable.fromClasspath("mcc_risk.json");
    }

    // --- acceptance criteria from IMPLEMENTATION-GUIDE Step 1.3 ---

    @Test
    void knownMcc5999ReturnsHalfRisk() {
        assertEquals(0.5f, table.getRisk("5999"), 0.0001f);
    }

    @Test
    void knownMcc7995ReturnsHighRisk() {
        assertEquals(0.85f, table.getRisk("7995"), 0.0001f);
    }

    @Test
    void unknownMccReturnsDefaultRisk() {
        assertEquals(MccRiskTable.DEFAULT_RISK, table.getRisk("UNKNOWN"), 0.0001f);
    }

    // --- full table coverage ---

    @Test
    void allKnownMccCodesReturnExpectedRisk() {
        assertEquals(0.15f, table.getRisk("5411"), 0.0001f);   // Supermarkets
        assertEquals(0.30f, table.getRisk("5812"), 0.0001f);   // Restaurants
        assertEquals(0.20f, table.getRisk("5912"), 0.0001f);   // Drug stores
        assertEquals(0.45f, table.getRisk("5944"), 0.0001f);   // Jewelry
        assertEquals(0.80f, table.getRisk("7801"), 0.0001f);   // Rental car
        assertEquals(0.75f, table.getRisk("7802"), 0.0001f);   // Hotel
        assertEquals(0.85f, table.getRisk("7995"), 0.0001f);   // Gambling
        assertEquals(0.35f, table.getRisk("4511"), 0.0001f);   // Airlines
        assertEquals(0.25f, table.getRisk("5311"), 0.0001f);   // Department stores
        assertEquals(0.50f, table.getRisk("5999"), 0.0001f);   // General merchandise
    }

    @Test
    void nullMccReturnsDefaultRisk() {
        assertEquals(MccRiskTable.DEFAULT_RISK, table.getRisk(null), 0.0001f);
    }

    @Test
    void throwsWhenResourceNotFound() {
        assertThrows(IllegalStateException.class,
            () -> MccRiskTable.fromClasspath("nonexistent.json"));
    }
}
