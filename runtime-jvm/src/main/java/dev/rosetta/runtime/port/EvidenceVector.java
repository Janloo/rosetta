package dev.rosetta.runtime.port;

import dev.rosetta.runtime.port.auth.AuthPort;
import dev.rosetta.runtime.port.auth.JwtAuthPort;
import dev.rosetta.runtime.port.auth.PureAuthPort;
import dev.rosetta.runtime.port.db.DbPort;
import dev.rosetta.runtime.port.fs.FsPort;
import dev.rosetta.runtime.port.http.HttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable capability evidence vector passed to compiled Rosetta {@code Artifact}s
 * (zero continuation capture, zero classpath scanning, zero reflection).
 */
public record EvidenceVector(
        HttpPort http,
        DbPort db,
        FsPort fs,
        ClockPort clock,
        IdPort id,
        HashPort hash,
        AuthPort auth,
        Map<String, ExtPort> extPorts
) {
    public EvidenceVector {
        auth = auth != null ? auth : defaultAuthForClock(clock);
        extPorts = (extPorts == null || extPorts.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(extPorts));
    }

    public EvidenceVector(
            HttpPort http,
            DbPort db,
            FsPort fs,
            ClockPort clock,
            IdPort id,
            HashPort hash
    ) {
        this(http, db, fs, clock, id, hash, defaultAuthForClock(clock), Map.of());
    }

    public EvidenceVector(
            HttpPort http,
            DbPort db,
            FsPort fs,
            ClockPort clock,
            IdPort id,
            HashPort hash,
            Map<String, ExtPort> extPorts
    ) {
        this(http, db, fs, clock, id, hash, defaultAuthForClock(clock), extPorts);
    }

    private static AuthPort defaultAuthForClock(ClockPort clock) {
        ClockPort effective = clock == null ? ClockPort.system() : clock;
        if (effective instanceof FixedClockPort) {
            return new PureAuthPort(effective);
        }
        return new JwtAuthPort(effective);
    }

    public ExtPort ext(String name) {
        Objects.requireNonNull(name, "name");
        ExtPort port = extPorts.get(name);
        if (port == null) {
            throw new IllegalStateException("ExtPort not wired in topology: " + name);
        }
        return port;
    }

    public EvidenceVector withHttp(HttpPort newHttp) {
        return new EvidenceVector(newHttp, db, fs, clock, id, hash, auth, extPorts);
    }

    public EvidenceVector withAuth(AuthPort newAuth) {
        return new EvidenceVector(http, db, fs, clock, id, hash, newAuth, extPorts);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private HttpPort http;
        private DbPort db;
        private FsPort fs;
        private ClockPort clock = ClockPort.system();
        private IdPort id = IdPort.random();
        private HashPort hash = HashPort.sha256();
        private AuthPort auth;
        private final Map<String, ExtPort> extPorts = new LinkedHashMap<>();

        private Builder() {
        }

        public Builder http(HttpPort http) {
            this.http = http;
            return this;
        }

        public Builder db(DbPort db) {
            this.db = db;
            return this;
        }

        public Builder fs(FsPort fs) {
            this.fs = fs;
            return this;
        }

        public Builder clock(ClockPort clock) {
            this.clock = clock;
            return this;
        }

        public Builder id(IdPort id) {
            this.id = id;
            return this;
        }

        public Builder hash(HashPort hash) {
            this.hash = hash;
            return this;
        }

        public Builder auth(AuthPort auth) {
            this.auth = auth;
            return this;
        }

        public Builder ext(String name, ExtPort port) {
            this.extPorts.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(port, "port"));
            return this;
        }

        public EvidenceVector build() {
            return new EvidenceVector(http, db, fs, clock, id, hash, auth, extPorts);
        }
    }
}
