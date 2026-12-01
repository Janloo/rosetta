package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "Payload for registering a new user account")
public record RegisterUserRequest(
        @Schema(
                description = "Unique user email address",
                example = "alice@example.com",
                format = "email",
                maxLength = 120,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 120, message = "length must be at most 120")
        @Email(regexp = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", message = "must be a valid email address")
        String email,

        @Schema(
                description = "Unique public username",
                example = "alice",
                minLength = 1,
                maxLength = 40,
                pattern = "^[A-Za-z0-9._-]+$",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(min = 1, max = 40, message = "length must be between 1 and 40")
        @Pattern(regexp = "^[A-Za-z0-9._-]+$", message = "must match ^[A-Za-z0-9._-]+$")
        String username,

        @Schema(
                description = "User password (8 to 128 characters)",
                example = "secretpass123",
                minLength = 8,
                maxLength = 128,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(min = 8, max = 128, message = "length must be between 8 and 128")
        String password
) {}
