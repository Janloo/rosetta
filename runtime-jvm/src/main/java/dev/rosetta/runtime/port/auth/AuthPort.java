package dev.rosetta.runtime.port.auth;

import dev.rosetta.runtime.core.Outcome;

import java.util.UUID;

/**
 * Built-in authentication capability port supporting password hashing/verification
 * and stateless token issuance/verification ({@code JwtAuth} / {@code PureAuth}).
 */
public interface AuthPort {

    String hashPassword(String raw);

    boolean verifyPassword(String raw, String hash);

    String issueToken(UUID userId);

    Outcome<UUID> verifyToken(String token);

    default boolean isReplay() {
        return false;
    }
}
