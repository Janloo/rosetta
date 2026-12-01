package dev.rosetta.bench01.dto;

import dev.rosetta.bench01.domain.Currency;
import dev.rosetta.bench01.domain.RecordStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "JSON payload persisted inside exported record files")
public record ExportedRecordFile(
        @Schema(description = "Record UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,

        @Schema(description = "Unique business code", minLength = 1, maxLength = 32, requiredMode = Schema.RequiredMode.REQUIRED)
        String code,

        @Schema(description = "Record title", minLength = 1, maxLength = 120, requiredMode = Schema.RequiredMode.REQUIRED)
        String title,

        @Schema(description = "Positive amount", exclusiveMinimum = true, minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        BigDecimal amount,

        @Schema(description = "ISO-4217 record currency", requiredMode = Schema.RequiredMode.REQUIRED)
        Currency currency,

        @Schema(description = "Record lifecycle status", requiredMode = Schema.RequiredMode.REQUIRED)
        RecordStatus status,

        @Schema(description = "Optimistic locking version", minimum = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        Integer version,

        @Schema(description = "Creation timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant createdAt,

        @Schema(description = "Last update timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant updatedAt,

        @Schema(description = "Export timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant exportedAt
) {}
