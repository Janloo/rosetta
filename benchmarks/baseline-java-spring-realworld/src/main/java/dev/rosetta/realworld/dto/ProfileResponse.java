package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Public user profile with caller follow state")
public record ProfileResponse(
        @Schema(description = "Profile username", minLength = 1, maxLength = 40, requiredMode = Schema.RequiredMode.REQUIRED)
        String username,

        @Schema(description = "Profile biography", maxLength = 300, requiredMode = Schema.RequiredMode.REQUIRED)
        String bio,

        @Schema(description = "Optional avatar image URL", maxLength = 255, nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String image,

        @Schema(description = "Whether the authenticated caller follows this profile", requiredMode = Schema.RequiredMode.REQUIRED)
        boolean following
) {}
