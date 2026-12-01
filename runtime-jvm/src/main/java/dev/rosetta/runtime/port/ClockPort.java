package dev.rosetta.runtime.port;

import java.time.Instant;

/**
 * Capability port for deterministic or system wall-clock timestamps.
 */
@FunctionalInterface
public interface ClockPort {

    Instant now();

    static ClockPort system() {
        return SysClockPort.INSTANCE;
    }
}
