package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record CustomerDto(
    @JsonProperty("avg_amount")      float        avgAmount,
    @JsonProperty("tx_count_24h")    int          txCount24h,
    @JsonProperty("known_merchants") List<String> knownMerchants
) {}
