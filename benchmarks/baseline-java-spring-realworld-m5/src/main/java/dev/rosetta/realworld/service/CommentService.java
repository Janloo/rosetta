package dev.rosetta.realworld.service;

import dev.rosetta.realworld.domain.ArticleEntity;
import dev.rosetta.realworld.domain.CommentEntity;
import dev.rosetta.realworld.domain.UserEntity;
import dev.rosetta.realworld.dto.CommentListResponse;
import dev.rosetta.realworld.dto.CommentResponse;
import dev.rosetta.realworld.dto.CreateCommentRequest;
import dev.rosetta.realworld.exception.ArticleLockedException;
import dev.rosetta.realworld.exception.ArticleNotFoundException;
import dev.rosetta.realworld.exception.CommentNotFoundException;
import dev.rosetta.realworld.exception.ForbiddenCommentException;
import dev.rosetta.realworld.exception.UnauthorizedException;
import dev.rosetta.realworld.mapper.RealWorldMapper;
import dev.rosetta.realworld.repository.ArticleRepository;
import dev.rosetta.realworld.repository.CommentRepository;
import dev.rosetta.realworld.repository.UserRepository;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CommentService {

    private final CommentRepository commentRepository;
    private final ArticleRepository articleRepository;
    private final UserRepository userRepository;
    private final RealWorldMapper mapper;

    public CommentService(
            CommentRepository commentRepository,
            ArticleRepository articleRepository,
            UserRepository userRepository,
            RealWorldMapper mapper
    ) {
        this.commentRepository = commentRepository;
        this.articleRepository = articleRepository;
        this.userRepository = userRepository;
        this.mapper = mapper;
    }

    @Transactional
    public CommentResponse addComment(AuthenticatedUser auth, String slug, CreateCommentRequest request) {
        UserEntity author = userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        ArticleEntity article = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        if (article.isLocked()) {
            throw new ArticleLockedException(slug);
        }
        CommentEntity comment = CommentEntity.createNew(
                article.getId(),
                author.getId(),
                author.getUsername(),
                request.body(),
                Instant.now()
        );
        CommentEntity saved = commentRepository.saveAndFlush(comment);
        return mapper.toCommentResponse(saved);
    }

    @Transactional(readOnly = true)
    public CommentListResponse listComments(String slug) {
        ArticleEntity article = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        List<CommentEntity> comments = commentRepository.findByArticleIdOrderByCreatedAtAscIdAsc(article.getId());
        return mapper.toCommentListResponse(comments);
    }

    @Transactional
    public void deleteComment(AuthenticatedUser auth, String slug, UUID commentId) {
        ArticleEntity article = articleRepository.findBySlug(slug)
                .orElseThrow(() -> new ArticleNotFoundException(slug));
        CommentEntity comment = commentRepository.findByIdAndArticleId(commentId, article.getId())
                .orElseThrow(() -> new CommentNotFoundException(commentId));
        if (!comment.getAuthorId().equals(auth.userId())) {
            throw new ForbiddenCommentException(commentId);
        }
        commentRepository.delete(comment);
        commentRepository.flush();
    }
}
