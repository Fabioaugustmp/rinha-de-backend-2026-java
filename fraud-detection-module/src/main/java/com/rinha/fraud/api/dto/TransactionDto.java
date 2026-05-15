package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record TransactionDto(
    @JsonProperty("amount")       float  amount,
    @JsonProperty("installments") int    installments,
    @JsonProperty("requested_at") String requestedAt
) {}
