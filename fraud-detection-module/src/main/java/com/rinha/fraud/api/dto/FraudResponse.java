package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record FraudResponse(
    @JsonProperty("approved")    boolean approved,
    @JsonProperty("fraud_score") float   fraudScore
) {}
