package dev.rosetta.bench01.dto;

import dev.rosetta.bench01.domain.Currency;
import dev.rosetta.bench01.domain.RecordStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

@Schema(description = "Payload for updating an existing record with optimistic locking")
public record UpdateRecordRequest(
        @Schema(
                description = "Updated human-readable record title",
                example = "Approved Invoice",
                minLength = 1,
                maxLength = 120,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 120, message = "length must be at most 120")
        String title,

        @Schema(
                description = "Strictly positive amount",
                example = "199.95",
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
        Currency currency,

        @Schema(
                description = "Target lifecycle status",
                example = "ACTIVE",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotNull(message = "must not be null")
        RecordStatus status,

        @Schema(
                description = "Expected optimistic lock version",
                example = "1",
                minimum = "1",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotNull(message = "must not be null")
        @Min(value = 1, message = "must be at least 1")
        Integer expectedVersion
) {}
