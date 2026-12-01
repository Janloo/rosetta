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
@Table(name = "comments")
public class CommentEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "article_id", nullable = false, updatable = false)
    private UUID articleId;

    @Column(name = "author_id", nullable = false, updatable = false)
    private UUID authorId;

    @Column(name = "author_username", length = 40, nullable = false)
    private String authorUsername;

    @Column(name = "body", length = 2000, nullable = false)
    private String body;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity;

    protected CommentEntity() {
        this.newEntity = false;
    }

    public static CommentEntity createNew(
            UUID articleId,
            UUID authorId,
            String authorUsername,
            String body,
            Instant now
    ) {
        CommentEntity entity = new CommentEntity();
        entity.id = UUID.randomUUID();
        entity.articleId = Objects.requireNonNull(articleId, "articleId must not be null");
        entity.authorId = Objects.requireNonNull(authorId, "authorId must not be null");
        entity.authorUsername = Objects.requireNonNull(authorUsername, "authorUsername must not be null");
        entity.body = Objects.requireNonNull(body, "body must not be null");
        entity.createdAt = Objects.requireNonNull(now, "now must not be null");
        entity.newEntity = true;
        return entity;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getArticleId() {
        return articleId;
    }

    public UUID getAuthorId() {
        return authorId;
    }

    public String getAuthorUsername() {
        return authorUsername;
    }

    public String getBody() {
        return body;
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
        if (!(other instanceof CommentEntity that)) {
            return false;
        }
        return Objects.equals(this.id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
