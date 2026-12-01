package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "Payload for authenticating an existing user")
public record LoginUserRequest(
        @Schema(
                description = "Registered email address",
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
                description = "User password",
                example = "secretpass123",
                maxLength = 128,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 128, message = "length must be at most 128")
        String password
) {}
