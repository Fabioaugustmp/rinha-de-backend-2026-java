package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record FraudRequest(
    @JsonProperty("id")               String             id,
    @JsonProperty("transaction")      TransactionDto     transaction,
    @JsonProperty("customer")         CustomerDto        customer,
    @JsonProperty("merchant")         MerchantDto        merchant,
    @JsonProperty("terminal")         TerminalDto        terminal,
    @JsonProperty("last_transaction") LastTransactionDto lastTransaction
) {}
