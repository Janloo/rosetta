package dev.rosetta.realworld.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

@Entity
@Table(
        name = "follows",
        uniqueConstraints = @UniqueConstraint(name = "uq_follows_pair", columnNames = {"follower_id", "followed_id"})
)
public class FollowEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "follower_id", nullable = false, updatable = false)
    private UUID followerId;

    @Column(name = "followed_id", nullable = false, updatable = false)
    private UUID followedId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity;

    protected FollowEntity() {
        this.newEntity = false;
    }

    public static FollowEntity createNew(UUID followerId, UUID followedId, Instant now) {
        FollowEntity entity = new FollowEntity();
        entity.id = UUID.randomUUID();
        entity.followerId = Objects.requireNonNull(followerId, "followerId must not be null");
        entity.followedId = Objects.requireNonNull(followedId, "followedId must not be null");
        entity.createdAt = Objects.requireNonNull(now, "now must not be null");
        entity.newEntity = true;
        return entity;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getFollowerId() {
        return followerId;
    }

    public UUID getFollowedId() {
        return followedId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FollowEntity that)) {
            return false;
        }
        return Objects.equals(this.id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
