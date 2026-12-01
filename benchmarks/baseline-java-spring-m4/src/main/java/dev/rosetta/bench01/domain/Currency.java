package dev.rosetta.bench01.domain;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Supported ISO-4217 record currency")
public enum Currency {
    EUR,
    USD,
    GBP
}
