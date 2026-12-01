package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Supported article export formats")
public enum ExportFormat {
    JSON,
    MARKDOWN
}
