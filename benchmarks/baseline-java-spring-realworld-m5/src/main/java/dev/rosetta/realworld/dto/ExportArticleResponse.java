package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "Result metadata of an atomic article file export")
public record ExportArticleResponse(
        @Schema(description = "Exported article UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID articleId,

        @Schema(description = "Exported article slug", minLength = 1, maxLength = 140, requiredMode = Schema.RequiredMode.REQUIRED)
        String slug,

        @Schema(description = "Export format used", requiredMode = Schema.RequiredMode.REQUIRED)
        ExportFormat format,

        @Schema(description = "Written file name inside the export directory", minLength = 1, example = "article-how-to-train-your-dragon.md", requiredMode = Schema.RequiredMode.REQUIRED)
        String fileName,

        @Schema(description = "Exact byte count written to disk", minimum = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        long bytesWritten,

        @Schema(description = "Lowercase SHA-256 hex digest of the exact exported file bytes", minLength = 64, maxLength = 64, pattern = "^[0-9a-f]{64}$", requiredMode = Schema.RequiredMode.REQUIRED)
        String checksumSha256,

        @Schema(description = "Export completion timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant exportedAt
) {}
