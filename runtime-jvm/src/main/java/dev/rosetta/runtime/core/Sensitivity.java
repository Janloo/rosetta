package dev.rosetta.runtime.core;

/**
 * GDPR Art. 25 / Art. 9 data sensitivity classification attached to schema fields.
 */
public enum Sensitivity {
    NONE,
    PII,
    SENSITIVE,
    SECRET,
    PSEUDO
}
