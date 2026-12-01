package dev.rosetta.bench01.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Supported record export formats")
public enum ExportFormat {
    JSON,
    CSV
}
