package dev.rosetta.realworld.service;

import dev.rosetta.realworld.domain.ArticleEntity;
import dev.rosetta.realworld.domain.FavoriteEntity;
import dev.rosetta.realworld.domain.UserEntity;
import dev.rosetta.realworld.dto.ArticleResponse;
import dev.rosetta.realworld.dto.CreateArticleRequest;
import dev.rosetta.realworld.dto.PageResponse;
import dev.rosetta.realworld.dto.TagListResponse;
import dev.rosetta.realworld.dto.UpdateArticleRequest;
import dev.rosetta.realworld.exception.ArticleLockedException;
import dev.rosetta.realworld.exception.ArticleNotFoundException;
import dev.rosetta.realworld.exception.DuplicateSlugException;
import dev.rosetta.realworld.exception.ForbiddenAuthorException;
import dev.rosetta.realworld.exception.InvalidSlugException;
import dev.rosetta.realworld.exception.OptimisticLockConflictException;
import dev.rosetta.realworld.exception.UnauthorizedException;
import dev.rosetta.realworld.mapper.RealWorldMapper;
import dev.rosetta.realworld.repository.ArticleRepository;
import dev.rosetta.realworld.repository.CommentRepository;
import dev.rosetta.realworld.repository.FavoriteRepository;
import dev.rosetta.realworld.repository.UserRepository;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ArticleService {

    static final Sort DEFAULT_SORT = Sort.by(
            Sort.Order.desc("createdAt"),
            Sort.Order.asc("id")
    );
    private static final int MAX_SLUG_LENGTH = 140;
    private static final int MAX_TAG_JSON_LENGTH = 1024;

    private final ArticleRepository articleRepository;
    private final UserRepository userRepository;
    private final FavoriteRepository favoriteRepository;
    private final CommentRepository commentRepository;
    private final RealWorldMapper mapper;
    private final JsonMapper jsonMapper;

    public ArticleService(
            ArticleRepository articleRepository,
            UserRepository userRepository,
            FavoriteRepository favoriteRepository,
            CommentRepository commentRepository,
            RealWorldMapper mapper,
            JsonMapper jsonMapper
    ) {
        this.articleRepository = articleRepository;
        this.userRepository = userRepository;
        this.favoriteRepository = favoriteRepository;
        this.commentRepository = commentRepository;
        this.mapper = mapper;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public ArticleResponse createArticle(AuthenticatedUser auth, CreateArticleRequest request) {
        UserEntity author = userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        String slug = slugify(request.title());
        if (articleRepository.existsBySlug(slug)) {
            throw new DuplicateSlugException(slug);
        }
        String tagListJson = serializeNormalizedTags(request.tagList());
        int readingTimeMinutes = computeReadingTimeMinutes(request.body());
        ArticleEntity entity = ArticleEntity.createNew(
                slug,
                request.title(),
                request.description(),
                request.body(),
                tagListJson,
                author.getId(),
                author.getUsername(),
                readingTimeMinutes,
                Instant.now()
        );
        ArticleEntity saved = articleRepository.saveAndFlush(entity);
        return mapper.toArticleResponse(saved);
    }

    @Transactional(readOnly = true)
    public PageResponse<ArticleResponse> listArticles(
            String tag,
            String author,
            String favorited,
            int page,
            int size
    ) {
        Pageable pageable = PageRequest.of(page, size, DEFAULT_SORT);
        Specification<ArticleEntity> spec = buildArticleSpecification(
                blankToNull(tag),
                blankToNull(author),
                blankToNull(favorited)
        );
        Page<ArticleEntity> result = articleRepository.findAll(spec, pageable);
        return mapper.toArticlePageResponse(result);
    }

    @Transactional(readOnly = true)
    public PageResponse<ArticleResponse> getFeed(AuthenticatedUser auth, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, DEFAULT_SORT);
        Page<ArticleEntity> result = articleRepository.findFeed(auth.userId(), pageable);
        return mapper.toArticlePageResponse(result);
    }

    @Transactional(readOnly = true)
    public ArticleResponse getArticleBySlug(String slug) {
        ArticleEntity entity = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        return mapper.toArticleResponse(entity);
    }

    @Transactional
    public ArticleResponse updateArticle(AuthenticatedUser auth, String slug, UpdateArticleRequest request) {
        ArticleEntity existing = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        if (!existing.getAuthorId().equals(auth.userId())) {
            throw new ForbiddenAuthorException(slug);
        }
        if (existing.isLocked()) {
            throw new ArticleLockedException(slug);
        }
        if (!Objects.equals(existing.getVersion(), request.expectedVersion())) {
            throw new OptimisticLockConflictException(slug, request.expectedVersion(), existing.getVersion());
        }

        String nextSlug = slugify(request.title());
        if (!nextSlug.equals(existing.getSlug()) && articleRepository.existsBySlug(nextSlug)) {
            throw new DuplicateSlugException(nextSlug);
        }

        String tagListJson = serializeNormalizedTags(request.tagList());
        int readingTimeMinutes = computeReadingTimeMinutes(request.body());
        boolean nextLocked = request.locked() != null ? request.locked() : existing.isLocked();
        Instant now = Instant.now();
        Instant nextUpdatedAt = now.isAfter(existing.getUpdatedAt())
                ? now
                : existing.getUpdatedAt().plusNanos(1_000);

        int updatedRows = articleRepository.updateWithOptimisticLock(
                existing.getId(),
                nextSlug,
                request.title(),
                request.description(),
                request.body(),
                tagListJson,
                readingTimeMinutes,
                nextLocked,
                nextUpdatedAt,
                request.expectedVersion()
        );
        if (updatedRows == 0) {
            throw new OptimisticLockConflictException(slug, request.expectedVersion(), existing.getVersion() + 1);
        }

        ArticleEntity saved = articleRepository.findById(existing.getId())
                .orElseThrow(() -> new ArticleNotFoundException(nextSlug));
        return mapper.toArticleResponse(saved);
    }

    @Transactional
    public void deleteArticle(AuthenticatedUser auth, String slug) {
        ArticleEntity existing = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        if (!existing.getAuthorId().equals(auth.userId())) {
            throw new ForbiddenAuthorException(slug);
        }
        commentRepository.deleteByArticleId(existing.getId());
        favoriteRepository.deleteByArticleId(existing.getId());
        articleRepository.delete(existing);
        articleRepository.flush();
    }

    @Transactional
    public ArticleResponse favoriteArticle(AuthenticatedUser auth, String slug) {
        userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        ArticleEntity article = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        if (!favoriteRepository.existsByUserIdAndArticleId(auth.userId(), article.getId())) {
            favoriteRepository.saveAndFlush(FavoriteEntity.createNew(auth.userId(), article.getId(), Instant.now()));
            int count = Math.toIntExact(favoriteRepository.countByArticleId(article.getId()));
            articleRepository.updateFavoritesCount(article.getId(), count);
            article = articleRepository.findById(article.getId())
                    .orElseThrow(() -> new ArticleNotFoundException(slug));
        }
        return mapper.toArticleResponse(article);
    }

    @Transactional
    public ArticleResponse unfavoriteArticle(AuthenticatedUser auth, String slug) {
        userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        ArticleEntity article = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        if (favoriteRepository.existsByUserIdAndArticleId(auth.userId(), article.getId())) {
            favoriteRepository.deleteByUserIdAndArticleId(auth.userId(), article.getId());
            favoriteRepository.flush();
            int count = Math.toIntExact(favoriteRepository.countByArticleId(article.getId()));
            articleRepository.updateFavoritesCount(article.getId(), count);
            article = articleRepository.findById(article.getId())
                    .orElseThrow(() -> new ArticleNotFoundException(slug));
        }
        return mapper.toArticleResponse(article);
    }

    @Transactional(readOnly = true)
    public TagListResponse listTags() {
        List<String> rawTagLists = articleRepository.findAllTagListJson();
        Set<String> sortedTags = new TreeSet<>();
        for (String tagJson : rawTagLists) {
            sortedTags.addAll(mapper.deserializeTags(tagJson));
        }
        return new TagListResponse(List.copyOf(sortedTags));
    }

    public int computeReadingTimeMinutes(String body) {
        if (body == null || body.isBlank()) {
            return 1;
        }
        int words = body.trim().split("\\s+").length;
        int minutes = (words + 199) / 200;
        return Math.max(1, minutes);
    }

    public String slugify(String title) {
        if (title == null) {
            throw new InvalidSlugException("title", "must not be null");
        }
        String slug = title.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.length() > MAX_SLUG_LENGTH) {
            slug = slug.substring(0, MAX_SLUG_LENGTH).replaceAll("-+$", "");
        }
        if (slug.isEmpty()) {
            throw new InvalidSlugException("title", "must contain at least one ASCII alphanumeric character");
        }
        return slug;
    }

    private String serializeNormalizedTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return "[]";
        }
        Set<String> uniqueTags = new LinkedHashSet<>();
        for (String tag : rawTags) {
            if (tag != null && !tag.isBlank()) {
                uniqueTags.add(tag.trim());
            }
        }
        String json = mapper.serializeTags(List.copyOf(uniqueTags));
        if (json.length() > MAX_TAG_JSON_LENGTH) {
            throw new InvalidSlugException("tagList", "serialized tagList exceeds 1024 characters");
        }
        return json;
    }

    private Specification<ArticleEntity> buildArticleSpecification(String tag, String author, String favorited) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (author != null) {
                predicates.add(cb.equal(root.get("authorUsername"), author));
            }
            if (tag != null) {
                String tagPattern = buildTagLikePattern(tag);
                predicates.add(cb.like(root.get("tagList"), tagPattern, '!'));
            }
            if (favorited != null) {
                Subquery<UUID> favSubquery = query.subquery(UUID.class);
                Root<FavoriteEntity> favRoot = favSubquery.from(FavoriteEntity.class);
                Root<UserEntity> userRoot = favSubquery.from(UserEntity.class);
                favSubquery.select(favRoot.get("id"))
                        .where(
                                cb.equal(favRoot.get("articleId"), root.get("id")),
                                cb.equal(favRoot.get("userId"), userRoot.get("id")),
                                cb.equal(userRoot.get("username"), favorited)
                        );
                predicates.add(cb.exists(favSubquery));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }

    private String buildTagLikePattern(String tag) {
        try {
            String jsonQuotedTag = jsonMapper.writeValueAsString(tag);
            String escaped = jsonQuotedTag
                    .replace("!", "!!")
                    .replace("%", "!%")
                    .replace("_", "!_");
            return "%" + escaped + "%";
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to quote tag filter", ex);
        }
    }

    private String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
