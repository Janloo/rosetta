package dev.rosetta.runtime.port.mem;

import dev.rosetta.runtime.port.ClockPort;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure deterministic clock port ({@code FixedClock}) with optional step advancement.
 */
public final class FixedClockPort implements ClockPort {

    private final AtomicReference<Instant> current;
    private final Duration autoStep;

    public FixedClockPort(Instant initial) {
        this(initial, Duration.ZERO);
    }

    public FixedClockPort(Instant initial, Duration autoStep) {
        this.current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
        this.autoStep = Objects.requireNonNull(autoStep, "autoStep");
    }

    public static FixedClockPort utc2026() {
        return new FixedClockPort(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Override
    public Instant now() {
        if (autoStep.isZero()) {
            return current.get();
        }
        return current.getAndUpdate(prev -> prev.plus(autoStep));
    }

    public void set(Instant instant) {
        current.set(Objects.requireNonNull(instant, "instant"));
    }

    public Instant advance(Duration delta) {
        Objects.requireNonNull(delta, "delta");
        return current.updateAndGet(prev -> prev.plus(delta));
    }
}
