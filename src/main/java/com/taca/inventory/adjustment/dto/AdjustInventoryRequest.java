package com.taca.inventory.adjustment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record AdjustInventoryRequest(
        @JsonProperty("delta_available") Long deltaAvailable,
        @JsonProperty("reason") String reason,
        @JsonProperty("version") Long version
) {
}