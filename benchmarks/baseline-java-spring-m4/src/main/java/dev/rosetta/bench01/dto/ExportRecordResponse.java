package dev.rosetta.bench01.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "Result metadata of an atomic record file export")
public record ExportRecordResponse(
        @Schema(description = "Exported record UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID recordId,

        @Schema(description = "Export format used", requiredMode = Schema.RequiredMode.REQUIRED)
        ExportFormat format,

        @Schema(description = "Written file name inside the export directory", minLength = 1, example = "record-00000000-0000-0000-0000-000000000000.json", requiredMode = Schema.RequiredMode.REQUIRED)
        String fileName,

        @Schema(description = "Exact byte count written to disk", minimum = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        long bytesWritten,

        @Schema(
                description = "Lowercase hex-encoded SHA-256 digest of the exact written file bytes",
                minLength = 64,
                maxLength = 64,
                pattern = "^[0-9a-f]{64}$",
                example = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        String checksumSha256,

        @Schema(description = "Export completion timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant exportedAt
) {}
