package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record MerchantDto(
    @JsonProperty("id")         String id,
    @JsonProperty("mcc")        String mcc,
    @JsonProperty("avg_amount") float  avgAmount
) {}
