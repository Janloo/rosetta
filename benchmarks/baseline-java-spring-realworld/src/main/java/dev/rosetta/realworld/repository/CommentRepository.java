package dev.rosetta.realworld.repository;

import dev.rosetta.realworld.domain.CommentEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CommentRepository extends JpaRepository<CommentEntity, UUID> {

    List<CommentEntity> findByArticleIdOrderByCreatedAtAscIdAsc(UUID articleId);

    Optional<CommentEntity> findByIdAndArticleId(UUID id, UUID articleId);

    void deleteByArticleId(UUID articleId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE CommentEntity c SET c.authorUsername = :username WHERE c.authorId = :authorId")
    int updateAuthorUsernameByAuthorId(@Param("authorId") UUID authorId, @Param("username") String username);
}
