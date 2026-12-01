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

        @Schema(description = "Export completion timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant exportedAt
) {}
