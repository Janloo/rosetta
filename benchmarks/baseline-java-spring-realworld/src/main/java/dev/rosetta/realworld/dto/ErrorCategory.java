package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Canonical error taxonomy category")
public enum ErrorCategory {
    VALIDATION,
    INVARIANT,
    CONTRACT,
    AUTH,
    SECURITY,
    DB_CONSTRAINT,
    DB_CONNECTIVITY,
    FS_IO,
    CONCURRENCY,
    NOT_FOUND,
    INTERNAL
}
