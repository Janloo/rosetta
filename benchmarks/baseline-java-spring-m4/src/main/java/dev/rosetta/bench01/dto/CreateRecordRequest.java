package dev.rosetta.bench01.dto;

import dev.rosetta.bench01.domain.Currency;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

@Schema(description = "Payload for creating a new record in DRAFT status")
public record CreateRecordRequest(
        @Schema(
                description = "Unique business code",
                example = "REC-001",
                minLength = 1,
                maxLength = 32,
                pattern = "^[A-Za-z0-9._-]+$",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 32, message = "length must be at most 32")
        @Pattern(regexp = "^[A-Za-z0-9._-]+$", message = "must match ^[A-Za-z0-9._-]+$")
        String code,

        @Schema(
                description = "Human-readable record title",
                example = "Initial Invoice",
                minLength = 1,
                maxLength = 120,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 120, message = "length must be at most 120")
        String title,

        @Schema(
                description = "Strictly positive monetary or quantity amount",
                example = "125.50",
                exclusiveMinimum = true,
                minimum = "0",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotNull(message = "must not be null")
        @DecimalMin(value = "0", inclusive = false, message = "must be greater than 0")
        BigDecimal amount,

        @Schema(
                description = "ISO-4217 record currency",
                example = "EUR",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotNull(message = "must not be null")
        Currency currency
) {}
