package dev.rosetta.realworld.repository;

import dev.rosetta.realworld.domain.ArticleEntity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ArticleRepository extends JpaRepository<ArticleEntity, UUID>, JpaSpecificationExecutor<ArticleEntity> {

    Optional<ArticleEntity> findBySlug(String slug);

    boolean existsBySlug(String slug);

    @Query("""
            SELECT a FROM ArticleEntity a
             WHERE a.authorId IN (
                 SELECT f.followedId FROM FollowEntity f WHERE f.followerId = :followerId
             )
            """)
    Page<ArticleEntity> findFeed(@Param("followerId") UUID followerId, Pageable pageable);

    @Query("SELECT a.tagList FROM ArticleEntity a")
    List<String> findAllTagListJson();

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE ArticleEntity a
               SET a.slug = :slug,
                   a.title = :title,
                   a.description = :description,
                   a.body = :body,
                   a.tagList = :tagList,
                   a.readingTimeMinutes = :readingTimeMinutes,
                   a.locked = :locked,
                   a.version = a.version + 1,
                   a.updatedAt = :updatedAt
             WHERE a.id = :id
               AND a.version = :expectedVersion
               AND a.locked = false
            """)
    int updateWithOptimisticLock(
            @Param("id") UUID id,
            @Param("slug") String slug,
            @Param("title") String title,
            @Param("description") String description,
            @Param("body") String body,
            @Param("tagList") String tagList,
            @Param("readingTimeMinutes") int readingTimeMinutes,
            @Param("locked") boolean locked,
            @Param("updatedAt") Instant updatedAt,
            @Param("expectedVersion") Integer expectedVersion
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ArticleEntity a SET a.favoritesCount = :favoritesCount WHERE a.id = :id")
    int updateFavoritesCount(@Param("id") UUID id, @Param("favoritesCount") int favoritesCount);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ArticleEntity a SET a.authorUsername = :username WHERE a.authorId = :authorId")
    int updateAuthorUsernameByAuthorId(@Param("authorId") UUID authorId, @Param("username") String username);
}
