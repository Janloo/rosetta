package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Service liveness response")
public record HealthResponse(
        @Schema(description = "Service health status", example = "UP", allowableValues = {"UP"}, requiredMode = Schema.RequiredMode.REQUIRED)
        String status
) {}
