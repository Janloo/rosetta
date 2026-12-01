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
@Table(name = "articles")
public class ArticleEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "slug", length = 140, nullable = false, unique = true)
    private String slug;

    @Column(name = "title", length = 160, nullable = false)
    private String title;

    @Column(name = "description", length = 300, nullable = false)
    private String description;

    @Column(name = "body", length = 10000, nullable = false)
    private String body;

    @Column(name = "tag_list", length = 1024, nullable = false)
    private String tagList;

    @Column(name = "author_id", nullable = false, updatable = false)
    private UUID authorId;

    @Column(name = "author_username", length = 40, nullable = false)
    private String authorUsername;

    @Column(name = "favorites_count", nullable = false)
    private Integer favoritesCount;

    @Column(name = "version", nullable = false)
    private Integer version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean newEntity;

    protected ArticleEntity() {
        this.newEntity = false;
    }

    public static ArticleEntity createNew(
            String slug,
            String title,
            String description,
            String body,
            String tagListJson,
            UUID authorId,
            String authorUsername,
            Instant now
    ) {
        ArticleEntity entity = new ArticleEntity();
        entity.id = UUID.randomUUID();
        entity.slug = Objects.requireNonNull(slug, "slug must not be null");
        entity.title = Objects.requireNonNull(title, "title must not be null");
        entity.description = Objects.requireNonNull(description, "description must not be null");
        entity.body = Objects.requireNonNull(body, "body must not be null");
        entity.tagList = Objects.requireNonNull(tagListJson, "tagListJson must not be null");
        entity.authorId = Objects.requireNonNull(authorId, "authorId must not be null");
        entity.authorUsername = Objects.requireNonNull(authorUsername, "authorUsername must not be null");
        entity.favoritesCount = 0;
        entity.version = 1;
        entity.createdAt = Objects.requireNonNull(now, "now must not be null");
        entity.updatedAt = now;
        entity.newEntity = true;
        return entity;
    }

    public static ArticleEntity existing(
            UUID id,
            String slug,
            String title,
            String description,
            String body,
            String tagListJson,
            UUID authorId,
            String authorUsername,
            Integer favoritesCount,
            Integer version,
            Instant createdAt,
            Instant updatedAt
    ) {
        ArticleEntity entity = new ArticleEntity();
        entity.id = Objects.requireNonNull(id, "id must not be null");
        entity.slug = Objects.requireNonNull(slug, "slug must not be null");
        entity.title = Objects.requireNonNull(title, "title must not be null");
        entity.description = Objects.requireNonNull(description, "description must not be null");
        entity.body = Objects.requireNonNull(body, "body must not be null");
        entity.tagList = Objects.requireNonNull(tagListJson, "tagListJson must not be null");
        entity.authorId = Objects.requireNonNull(authorId, "authorId must not be null");
        entity.authorUsername = Objects.requireNonNull(authorUsername, "authorUsername must not be null");
        entity.favoritesCount = Objects.requireNonNull(favoritesCount, "favoritesCount must not be null");
        entity.version = Objects.requireNonNull(version, "version must not be null");
        entity.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        entity.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        entity.newEntity = false;
        return entity;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getSlug() {
        return slug;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public String getBody() {
        return body;
    }

    public String getTagList() {
        return tagList;
    }

    public UUID getAuthorId() {
        return authorId;
    }

    public String getAuthorUsername() {
        return authorUsername;
    }

    public Integer getFavoritesCount() {
        return favoritesCount;
    }

    public Integer getVersion() {
        return version;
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
        if (!(other instanceof ArticleEntity that)) {
            return false;
        }
        return Objects.equals(this.id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
