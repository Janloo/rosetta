package dev.rosetta.bench01.domain;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Record lifecycle status")
public enum RecordStatus {
    DRAFT,
    ACTIVE,
    ARCHIVED
}
