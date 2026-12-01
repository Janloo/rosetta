package dev.rosetta.runtime.port;

import java.util.UUID;

/**
 * Capability port for UUID generation ({@code RandomUuid} or {@code SeqUuid}).
 */
@FunctionalInterface
public interface IdPort {

    UUID uuid();

    static IdPort random() {
        return RandomUuidPort.INSTANCE;
    }
}
