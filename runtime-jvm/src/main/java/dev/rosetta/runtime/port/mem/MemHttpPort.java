package dev.rosetta.runtime.port.mem;

import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.http.StandardHttpPort;

/**
 * Pure in-memory HTTP capability port ({@code MemHttp}) for container-free {@code < 200 ms} verification.
 */
public final class MemHttpPort extends StandardHttpPort {

    public MemHttpPort() {
        super(FixedClockPort.utc2026());
    }

    public MemHttpPort(ClockPort clock) {
        super(clock);
    }
}
