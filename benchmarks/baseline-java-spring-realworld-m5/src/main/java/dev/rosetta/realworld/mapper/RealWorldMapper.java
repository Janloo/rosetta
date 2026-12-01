package dev.rosetta.realworld.mapper;

import dev.rosetta.realworld.domain.ArticleEntity;
import dev.rosetta.realworld.domain.CommentEntity;
import dev.rosetta.realworld.domain.UserEntity;
import dev.rosetta.realworld.dto.ArticleResponse;
import dev.rosetta.realworld.dto.CommentListResponse;
import dev.rosetta.realworld.dto.CommentResponse;
import dev.rosetta.realworld.dto.ExportedArticleFile;
import dev.rosetta.realworld.dto.PageResponse;
import dev.rosetta.realworld.dto.ProfileResponse;
import dev.rosetta.realworld.dto.UserResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
public class RealWorldMapper {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final JsonMapper jsonMapper;

    public RealWorldMapper(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public UserResponse toUserResponse(UserEntity user, String token) {
        return new UserResponse(
                user.getId(),
                user.getEmail(),
                user.getUsername(),
                user.getBio(),
                user.getImage(),
                token
        );
    }

    public ProfileResponse toProfileResponse(UserEntity user, boolean following) {
        return new ProfileResponse(
                user.getUsername(),
                user.getBio(),
                user.getImage(),
                following
        );
    }

    public ArticleResponse toArticleResponse(ArticleEntity entity) {
        return new ArticleResponse(
                entity.getId(),
                entity.getSlug(),
                entity.getTitle(),
                entity.getDescription(),
                entity.getBody(),
                deserializeTags(entity.getTagList()),
                entity.getAuthorId(),
                entity.getAuthorUsername(),
                entity.getFavoritesCount(),
                entity.getVersion(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getReadingTimeMinutes(),
                entity.isLocked()
        );
    }

    public PageResponse<ArticleResponse> toArticlePageResponse(Page<ArticleEntity> page) {
        List<ArticleResponse> items = page.getContent().stream()
                .map(this::toArticleResponse)
                .toList();
        return new PageResponse<>(
                items,
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages()
        );
    }

    public CommentResponse toCommentResponse(CommentEntity entity) {
        return new CommentResponse(
                entity.getId(),
                entity.getArticleId(),
                entity.getAuthorId(),
                entity.getAuthorUsername(),
                entity.getBody(),
                entity.getCreatedAt()
        );
    }

    public CommentListResponse toCommentListResponse(List<CommentEntity> comments) {
        List<CommentResponse> mapped = comments.stream()
                .map(this::toCommentResponse)
                .toList();
        return new CommentListResponse(mapped);
    }

    public ExportedArticleFile toExportedArticleFile(ArticleResponse article, Instant exportedAt) {
        return new ExportedArticleFile(
                article.id(),
                article.slug(),
                article.title(),
                article.description(),
                article.body(),
                article.tagList(),
                article.authorId(),
                article.authorUsername(),
                article.favoritesCount(),
                article.version(),
                article.createdAt(),
                article.updatedAt(),
                article.readingTimeMinutes(),
                article.locked(),
                exportedAt
        );
    }

    public String serializeTags(List<String> tags) {
        try {
            return jsonMapper.writeValueAsString(tags == null ? List.of() : tags);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize tagList to JSON", ex);
        }
    }

    public List<String> deserializeTags(String tagListJson) {
        if (tagListJson == null || tagListJson.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = jsonMapper.readValue(tagListJson, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize tagList JSON", ex);
        }
    }
}
