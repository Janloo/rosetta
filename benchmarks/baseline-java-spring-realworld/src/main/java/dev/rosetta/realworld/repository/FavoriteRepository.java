package dev.rosetta.realworld.repository;

import dev.rosetta.realworld.domain.FavoriteEntity;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FavoriteRepository extends JpaRepository<FavoriteEntity, UUID> {

    boolean existsByUserIdAndArticleId(UUID userId, UUID articleId);

    void deleteByUserIdAndArticleId(UUID userId, UUID articleId);

    void deleteByArticleId(UUID articleId);

    long countByArticleId(UUID articleId);
}
