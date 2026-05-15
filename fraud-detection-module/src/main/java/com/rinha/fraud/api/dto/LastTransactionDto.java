package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record LastTransactionDto(
    @JsonProperty("timestamp")       String timestamp,
    @JsonProperty("km_from_current") float  kmFromCurrent
) {}
