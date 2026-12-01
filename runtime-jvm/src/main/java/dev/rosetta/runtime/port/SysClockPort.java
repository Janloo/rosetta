package dev.rosetta.runtime.port;

import java.time.Instant;

/**
 * Production system UTC clock provider ({@code SysClock}).
 */
public final class SysClockPort implements ClockPort {

    public static final SysClockPort INSTANCE = new SysClockPort();

    @Override
    public Instant now() {
        return Instant.now();
    }
}
