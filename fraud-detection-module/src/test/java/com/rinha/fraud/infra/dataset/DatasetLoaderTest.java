package com.rinha.fraud.infra.dataset;

import com.rinha.fraud.domain.search.QuantizedDataset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DatasetLoaderTest {

    private static QuantizedDataset dataset;

    @BeforeAll
    static void loadFixture() {
        // test-references.json is plain JSON (not gzipped) — 100 entries
        dataset = new DatasetLoader().load("test-references.json");
    }

    @Test
    void sizeIs100() {
        assertEquals(100, dataset.size());
    }

    @Test
    void firstVectorIsAllZerosQuantized() {
        // Entry 0: all-zeros vector → quantize(0.0f) == 0 for all dims
        int offset = dataset.vectorOffset(0);
        byte[] raw = dataset.rawVectors();
        for (int d = 0; d < QuantizedDataset.DIMS; d++) {
            assertEquals(0, raw[offset + d],
                "dim[%d] of entry 0 should be 0".formatted(d));
        }
    }

    @Test
    void firstVectorIsLegit() {
        assertFalse(dataset.isFraud(0), "Entry 0 should be legit");
    }

    @Test
    void secondVectorIsAllOnesQuantized() {
        // Entry 1: all-ones vector → quantize(1.0f) == 127
        int offset = dataset.vectorOffset(1);
        byte[] raw = dataset.rawVectors();
        for (int d = 0; d < QuantizedDataset.DIMS; d++) {
            assertEquals(127, raw[offset + d],
                "dim[%d] of entry 1 should be 127".formatted(d));
        }
    }

    @Test
    void secondVectorIsFraud() {
        assertTrue(dataset.isFraud(1), "Entry 1 should be fraud");
    }

    @Test
    void labelEncodingIsCorrect() {
        // Entry 0 = legit, Entry 1 = fraud — verify raw label bytes
        byte[] labels = dataset.rawLabels();
        assertEquals(QuantizedDataset.LEGIT, labels[0]);
        assertEquals(QuantizedDataset.FRAUD, labels[1]);
    }

    @Test
    void vectorOffsetIsLinear() {
        for (int i = 0; i < dataset.size(); i++) {
            assertEquals(i * QuantizedDataset.DIMS, dataset.vectorOffset(i));
        }
    }

    @Test
    void allQuantizedValuesInValidRange() {
        byte[] raw = dataset.rawVectors();
        for (int i = 0; i < dataset.size() * QuantizedDataset.DIMS; i++) {
            int v = raw[i] & 0xFF;
            assertTrue(v >= 0 && v <= 127,
                "Entry byte[%d]=%d is out of valid [0,127] range".formatted(i, raw[i]));
        }
    }

    @Test
    void throwsOnMissingResource() {
        assertThrows(DatasetLoadException.class,
            () -> new DatasetLoader().load("does-not-exist.json"));
    }
}
