package dev.rosetta.runtime.port.db;

import java.util.Objects;
import java.util.UUID;

/**
 * Type-safe, parameterized relational filter predicates recognized by {@link JdbcDbPort}
 * and {@link dev.rosetta.runtime.port.mem.MemDbPort} (zero raw SQL string interpolation).
 */
public sealed interface DbFilterPredicate permits
        DbFilterPredicate.ContainsTag,
        DbFilterPredicate.FavoritedByUsername,
        DbFilterPredicate.FollowedByUser {

    record ContainsTag(String tag) implements DbFilterPredicate {
        public ContainsTag {
            Objects.requireNonNull(tag, "tag");
        }
    }

    record FavoritedByUsername(String username) implements DbFilterPredicate {
        public FavoritedByUsername {
            Objects.requireNonNull(username, "username");
        }
    }

    record FollowedByUser(UUID followerId) implements DbFilterPredicate {
        public FollowedByUser {
            Objects.requireNonNull(followerId, "followerId");
        }
    }
}
