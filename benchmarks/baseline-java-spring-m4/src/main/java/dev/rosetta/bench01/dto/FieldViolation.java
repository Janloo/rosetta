package dev.rosetta.bench01.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Field-level validation violation detail")
public record FieldViolation(
        @Schema(description = "Invalid field or parameter name", minLength = 1, example = "amount", requiredMode = Schema.RequiredMode.REQUIRED)
        String field,

        @Schema(description = "Human-readable validation failure reason", minLength = 1, example = "must be greater than 0", requiredMode = Schema.RequiredMode.REQUIRED)
        String message
) {}
