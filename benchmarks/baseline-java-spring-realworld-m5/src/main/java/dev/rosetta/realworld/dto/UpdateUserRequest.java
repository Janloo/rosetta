package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "Payload for partially updating the authenticated user profile")
public record UpdateUserRequest(
        @Schema(
                description = "Updated email address",
                example = "alice.updated@example.com",
                format = "email",
                maxLength = 120,
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(max = 120, message = "length must be at most 120")
        @Email(regexp = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", message = "must be a valid email address")
        String email,

        @Schema(
                description = "Updated username",
                example = "alice_new",
                minLength = 1,
                maxLength = 40,
                pattern = "^[A-Za-z0-9._-]+$",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(min = 1, max = 40, message = "length must be between 1 and 40")
        @Pattern(regexp = "^[A-Za-z0-9._-]+$", message = "must match ^[A-Za-z0-9._-]+$")
        String username,

        @Schema(
                description = "Updated password (8 to 128 characters)",
                example = "newsecretpass123",
                minLength = 8,
                maxLength = 128,
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(min = 8, max = 128, message = "length must be between 8 and 128")
        @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
        String password,

        @Schema(
                description = "Updated user biography",
                example = "Software engineer working on Rosetta",
                maxLength = 300,
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(max = 300, message = "length must be at most 300")
        String bio,

        @Schema(
                description = "Updated avatar image URL",
                example = "https://example.com/avatar.png",
                maxLength = 255,
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(max = 255, message = "length must be at most 255")
        String image
) {}
