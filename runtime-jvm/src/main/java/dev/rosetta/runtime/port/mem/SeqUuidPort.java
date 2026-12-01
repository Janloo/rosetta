package dev.rosetta.runtime.port.mem;

import dev.rosetta.runtime.port.IdPort;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure deterministic sequential RFC-4122 v4-shaped UUID generator ({@code SeqUuid}).
 */
public final class SeqUuidPort implements IdPort {

    private final long mostSigBits;
    private final AtomicLong counter;

    public SeqUuidPort() {
        this(0L, 0L);
    }

    public SeqUuidPort(long seed) {
        this(seed, 0L);
    }

    public SeqUuidPort(long seed, long initialSequence) {
        // Set version 4 nibble (0x4000) to guarantee valid canonical UUID shape
        long msb = (seed & ~0x000000000000F000L) | 0x0000000000004000L;
        this.mostSigBits = msb;
        this.counter = new AtomicLong(initialSequence);
    }

    @Override
    public UUID uuid() {
        long seq = counter.incrementAndGet();
        // Set IETF variant bits (10xx in top bits of LSB)
        long lsb = (seq & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(mostSigBits, lsb);
    }

    public long currentSequence() {
        return counter.get();
    }
}
