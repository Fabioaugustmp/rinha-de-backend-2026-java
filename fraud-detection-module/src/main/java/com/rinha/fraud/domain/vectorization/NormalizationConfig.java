package com.rinha.fraud.domain.vectorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;

/**
 * Typed holder for normalization.json constants.
 * Loaded once at startup via {@link #fromClasspath(String)}.
 */
public record NormalizationConfig(
    @JsonProperty("max_amount")              float maxAmount,
    @JsonProperty("max_installments")        float maxInstallments,
    @JsonProperty("amount_vs_avg_ratio")     float amountVsAvgRatio,
    @JsonProperty("max_minutes")             float maxMinutes,
    @JsonProperty("max_km")                  float maxKm,
    @JsonProperty("max_tx_count_24h")        float maxTxCount24h,
    @JsonProperty("max_merchant_avg_amount") float maxMerchantAvgAmount
) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Loads the normalization config from a classpath resource.
     *
     * @param path classpath-relative path (e.g. "normalization.json")
     * @return populated NormalizationConfig
     * @throws IllegalStateException if the resource cannot be read
     */
    public static NormalizationConfig fromClasspath(String path) {
        try (InputStream in = NormalizationConfig.class
                .getClassLoader()
                .getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Classpath resource not found: " + path);
            }
            return MAPPER.readValue(in, NormalizationConfig.class);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load normalization config from: " + path, e);
        }
    }
}
