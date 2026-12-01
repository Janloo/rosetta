package dev.rosetta.realworld.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "users")
public class UserEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "email", length = 120, nullable = false, unique = true)
    private String email;

    @Column(name = "username", length = 40, nullable = false, unique = true)
    private String username;

    @Column(name = "password_hash", length = 255, nullable = false)
    private String passwordHash;

    @Column(name = "bio", length = 300, nullable = false)
    private String bio;

    @Column(name = "image", length = 255)
    private String image;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean newEntity;

    protected UserEntity() {
        this.newEntity = false;
    }

    public static UserEntity createNew(
            String email,
            String username,
            String passwordHash,
            Instant now
    ) {
        UserEntity entity = new UserEntity();
        entity.id = UUID.randomUUID();
        entity.email = Objects.requireNonNull(email, "email must not be null");
        entity.username = Objects.requireNonNull(username, "username must not be null");
        entity.passwordHash = Objects.requireNonNull(passwordHash, "passwordHash must not be null");
        entity.bio = "";
        entity.image = null;
        entity.createdAt = Objects.requireNonNull(now, "now must not be null");
        entity.updatedAt = now;
        entity.newEntity = true;
        return entity;
    }

    public void updateProfile(
            String email,
            String username,
            String passwordHash,
            String bio,
            String image,
            boolean updateImage,
            Instant now
    ) {
        if (email != null) {
            this.email = email;
        }
        if (username != null) {
            this.username = username;
        }
        if (passwordHash != null) {
            this.passwordHash = passwordHash;
        }
        if (bio != null) {
            this.bio = bio;
        }
        if (updateImage) {
            this.image = image;
        }
        Instant candidate = Objects.requireNonNull(now, "now must not be null");
        this.updatedAt = candidate.isAfter(this.updatedAt) ? candidate : this.updatedAt.plusNanos(1_000);
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getBio() {
        return bio;
    }

    public String getImage() {
        return image;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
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
        if (!(other instanceof UserEntity that)) {
            return false;
        }
        return Objects.equals(this.id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
