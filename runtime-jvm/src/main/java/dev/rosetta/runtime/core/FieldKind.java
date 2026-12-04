package dev.rosetta.runtime.core;

/**
 * Structural type kind for runtime boundary schema validation.
 */
public enum FieldKind {
    STR,
    INT,
    DEC,
    BOOL,
    UUID,
    TIME,
    DATE,
    BYTES,
    ENUM,
    RECORD,
    LIST,
    OPT
}
