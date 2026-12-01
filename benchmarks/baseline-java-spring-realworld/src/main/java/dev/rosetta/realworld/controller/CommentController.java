package dev.rosetta.realworld.controller;

import dev.rosetta.realworld.dto.CommentListResponse;
import dev.rosetta.realworld.dto.CommentResponse;
import dev.rosetta.realworld.dto.CreateCommentRequest;
import dev.rosetta.realworld.service.CommentService;
import dev.rosetta.realworld.service.JwtAuthService;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/articles/{slug}/comments")
public class CommentController {

    private final CommentService commentService;
    private final JwtAuthService jwtAuthService;

    public CommentController(CommentService commentService, JwtAuthService jwtAuthService) {
        this.commentService = commentService;
        this.jwtAuthService = jwtAuthService;
    }

    @PostMapping
    public ResponseEntity<CommentResponse> addComment(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug,
            @Valid @RequestBody CreateCommentRequest request
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.status(HttpStatus.CREATED).body(commentService.addComment(auth, slug, request));
    }

    @GetMapping
    public ResponseEntity<CommentListResponse> listComments(
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug
    ) {
        return ResponseEntity.ok(commentService.listComments(slug));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteComment(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable @Size(min = 1, max = 140) @Pattern(regexp = "^[a-z0-9-]+$") String slug,
            @PathVariable UUID id
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        commentService.deleteComment(auth, slug, id);
        return ResponseEntity.noContent().build();
    }
}
