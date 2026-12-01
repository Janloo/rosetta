package dev.rosetta.realworld.controller;

import dev.rosetta.realworld.dto.TagListResponse;
import dev.rosetta.realworld.service.ArticleService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/tags")
public class TagController {

    private final ArticleService articleService;

    public TagController(ArticleService articleService) {
        this.articleService = articleService;
    }

    @GetMapping
    public ResponseEntity<TagListResponse> listTags() {
        return ResponseEntity.ok(articleService.listTags());
    }
}
