package dev.rosetta.realworld.controller;

import dev.rosetta.realworld.dto.ArticleResponse;
import dev.rosetta.realworld.dto.CreateArticleRequest;
import dev.rosetta.realworld.dto.ExportArticleRequest;
import dev.rosetta.realworld.dto.ExportArticleResponse;
import dev.rosetta.realworld.dto.PageResponse;
import dev.rosetta.realworld.dto.UpdateArticleRequest;
import dev.rosetta.realworld.service.ArticleExportService;
import dev.rosetta.realworld.service.ArticleService;
import dev.rosetta.realworld.service.JwtAuthService;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/articles")
public class ArticleController {

    private final ArticleService articleService;
    private final ArticleExportService articleExportService;
    private final JwtAuthService jwtAuthService;

    public ArticleController(
            ArticleService articleService,
            ArticleExportService articleExportService,
            JwtAuthService jwtAuthService
    ) {
        this.articleService = articleService;
        this.articleExportService = articleExportService;
        this.jwtAuthService = jwtAuthService;
    }

    @PostMapping
    public ResponseEntity<ArticleResponse> createArticle(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody CreateArticleRequest request
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        ArticleResponse created = articleService.createArticle(auth, request);
        return ResponseEntity.created(URI.create("/api/articles/" + created.slug())).body(created);
    }

    @GetMapping
    public ResponseEntity<PageResponse<ArticleResponse>> listArticles(
            @RequestParam(name = "tag", required = false) String tag,
            @RequestParam(name = "author", required = false) String author,
            @RequestParam(name = "favorited", required = false) String favorited,
            @RequestParam(name = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        return ResponseEntity.ok(articleService.listArticles(tag, author, favorited, page, size));
    }

    @GetMapping("/feed")
    public ResponseEntity<PageResponse<ArticleResponse>> getFeed(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(name = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(articleService.getFeed(auth, page, size));
    }

    @GetMapping("/{slug}")
    public ResponseEntity<ArticleResponse> getArticle(
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug
    ) {
        return ResponseEntity.ok(articleService.getArticleBySlug(slug));
    }

    @PutMapping("/{slug}")
    public ResponseEntity<ArticleResponse> updateArticle(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug,
            @Valid @RequestBody UpdateArticleRequest request
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(articleService.updateArticle(auth, slug, request));
    }

    @DeleteMapping("/{slug}")
    public ResponseEntity<Void> deleteArticle(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        articleService.deleteArticle(auth, slug);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{slug}/favorite")
    public ResponseEntity<ArticleResponse> favoriteArticle(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(articleService.favoriteArticle(auth, slug));
    }

    @DeleteMapping("/{slug}/favorite")
    public ResponseEntity<ArticleResponse> unfavoriteArticle(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(articleService.unfavoriteArticle(auth, slug));
    }

    @PostMapping("/{slug}/export")
    public ResponseEntity<ExportArticleResponse> exportArticle(
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug,
            @Valid @RequestBody(required = false) ExportArticleRequest request
    ) {
        return ResponseEntity.ok(articleExportService.exportArticle(slug, request));
    }
}
