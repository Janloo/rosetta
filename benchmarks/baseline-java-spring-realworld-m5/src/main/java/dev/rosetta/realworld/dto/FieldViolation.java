package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Field-level validation violation detail")
public record FieldViolation(
        @Schema(description = "Invalid field or parameter name", minLength = 1, example = "title", requiredMode = Schema.RequiredMode.REQUIRED)
        String field,

        @Schema(description = "Human-readable validation failure reason", minLength = 1, example = "must not be blank", requiredMode = Schema.RequiredMode.REQUIRED)
        String message
) {}
