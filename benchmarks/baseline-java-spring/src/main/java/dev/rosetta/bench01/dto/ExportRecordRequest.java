package dev.rosetta.bench01.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Optional payload selecting the export file format")
public record ExportRecordRequest(
        @Schema(
                description = "Target export format (defaults to JSON when omitted)",
                defaultValue = "JSON",
                example = "JSON",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        ExportFormat format
) {}
