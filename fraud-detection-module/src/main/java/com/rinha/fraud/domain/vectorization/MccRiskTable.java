package com.rinha.fraud.domain.vectorization;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Maps MCC string codes to float risk scores.
 * Provides DEFAULT_RISK (0.5) for unknown MCCs.
 */
public final class MccRiskTable {

    public static final float DEFAULT_RISK = 0.5f;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Float>> MAP_TYPE =
            new TypeReference<>() {};

    private final HashMap<String, Float> table;

    private MccRiskTable(HashMap<String, Float> table) {
        this.table = table;
    }

    /**
     * Build from a classpath resource (e.g. "mcc_risk.json").
     *
     * @param path classpath-relative path
     * @return populated MccRiskTable
     * @throws IllegalStateException if the resource cannot be read
     */
    public static MccRiskTable fromClasspath(String path) {
        try (InputStream in = MccRiskTable.class
                .getClassLoader()
                .getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Classpath resource not found: " + path);
            }
            Map<String, Float> raw = MAPPER.readValue(in, MAP_TYPE);
            // initial capacity 16 → no resize for ≤ 10 entries
            HashMap<String, Float> map = new HashMap<>(16);
            map.putAll(raw);
            return new MccRiskTable(map);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load MCC risk table from: " + path, e);
        }
    }

    /**
     * Returns the risk score for the given MCC code,
     * or {@link #DEFAULT_RISK} if the MCC is not in the table.
     *
     * @param mcc MCC string (e.g. "5411")
     * @return float risk score in [0.0, 1.0]
     */
    public float getRisk(String mcc) {
        Float risk = table.get(mcc);
        return risk != null ? risk : DEFAULT_RISK;
    }
}
