package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record TerminalDto(
    @JsonProperty("is_online")    boolean isOnline,
    @JsonProperty("card_present") boolean cardPresent,
    @JsonProperty("km_from_home") float   kmFromHome
) {}
