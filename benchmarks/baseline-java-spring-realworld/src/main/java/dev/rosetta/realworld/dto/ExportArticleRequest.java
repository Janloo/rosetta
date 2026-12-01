package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Optional payload selecting the article export format")
public record ExportArticleRequest(
        @Schema(
                description = "Target export format (defaults to JSON when omitted)",
                defaultValue = "JSON",
                example = "JSON",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        ExportFormat format
) {}
