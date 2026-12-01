package dev.rosetta.runtime.port;

import java.util.UUID;

/**
 * Production cryptographically backed random UUID provider ({@code RandomUuid}).
 */
public final class RandomUuidPort implements IdPort {

    public static final RandomUuidPort INSTANCE = new RandomUuidPort();

    @Override
    public UUID uuid() {
        return UUID.randomUUID();
    }
}
