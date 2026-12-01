package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;

@Schema(description = "Authenticated user payload with JWT")
public record UserResponse(
        @Schema(description = "User UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,

        @Schema(description = "User email address", format = "email", maxLength = 120, requiredMode = Schema.RequiredMode.REQUIRED)
        String email,

        @Schema(description = "Public username", minLength = 1, maxLength = 40, requiredMode = Schema.RequiredMode.REQUIRED)
        String username,

        @Schema(description = "User biography", maxLength = 300, requiredMode = Schema.RequiredMode.REQUIRED)
        String bio,

        @Schema(description = "Optional avatar image URL", maxLength = 255, nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String image,

        @Schema(description = "Signed JWT bearer token", minLength = 1, requiredMode = Schema.RequiredMode.REQUIRED)
        String token
) {}
