package dev.rosetta.realworld.service;

import dev.rosetta.realworld.domain.UserEntity;
import dev.rosetta.realworld.dto.LoginUserRequest;
import dev.rosetta.realworld.dto.RegisterUserRequest;
import dev.rosetta.realworld.dto.UpdateUserRequest;
import dev.rosetta.realworld.dto.UserResponse;
import dev.rosetta.realworld.exception.DuplicateUserException;
import dev.rosetta.realworld.exception.InvalidCredentialsException;
import dev.rosetta.realworld.exception.UnauthorizedException;
import dev.rosetta.realworld.mapper.RealWorldMapper;
import dev.rosetta.realworld.repository.ArticleRepository;
import dev.rosetta.realworld.repository.CommentRepository;
import dev.rosetta.realworld.repository.UserRepository;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import java.time.Instant;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    private final UserRepository userRepository;
    private final ArticleRepository articleRepository;
    private final CommentRepository commentRepository;
    private final PasswordHashService passwordHashService;
    private final JwtAuthService jwtAuthService;
    private final RealWorldMapper mapper;

    public UserService(
            UserRepository userRepository,
            ArticleRepository articleRepository,
            CommentRepository commentRepository,
            PasswordHashService passwordHashService,
            JwtAuthService jwtAuthService,
            RealWorldMapper mapper
    ) {
        this.userRepository = userRepository;
        this.articleRepository = articleRepository;
        this.commentRepository = commentRepository;
        this.passwordHashService = passwordHashService;
        this.jwtAuthService = jwtAuthService;
        this.mapper = mapper;
    }

    @Transactional
    public UserResponse register(RegisterUserRequest request) {
        String email = normalizeEmail(request.email());
        String username = request.username().trim();
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw new DuplicateUserException("Email is already registered");
        }
        if (userRepository.existsByUsername(username)) {
            throw new DuplicateUserException("Username is already registered");
        }
        String passwordHash = passwordHashService.hash(request.password());
        UserEntity user = UserEntity.createNew(email, username, passwordHash, Instant.now());
        UserEntity saved = userRepository.saveAndFlush(user);
        String token = jwtAuthService.issueToken(saved.getId(), saved.getUsername());
        return mapper.toUserResponse(saved, token);
    }

    @Transactional(readOnly = true)
    public UserResponse login(LoginUserRequest request) {
        String email = normalizeEmail(request.email());
        UserEntity user = userRepository.findByEmailIgnoreCase(email)
                .orElseThrow(InvalidCredentialsException::new);
        if (!passwordHashService.verify(request.password(), user.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }
        String token = jwtAuthService.issueToken(user.getId(), user.getUsername());
        return mapper.toUserResponse(user, token);
    }

    @Transactional(readOnly = true)
    public UserResponse getCurrentUser(AuthenticatedUser auth) {
        UserEntity user = userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        return mapper.toUserResponse(user, auth.token());
    }

    @Transactional
    public UserResponse updateCurrentUser(AuthenticatedUser auth, UpdateUserRequest request) {
        UserEntity user = userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));

        String nextEmail = request.email() == null ? null : normalizeEmail(request.email());
        if (nextEmail != null && userRepository.existsByEmailIgnoreCaseAndIdNot(nextEmail, user.getId())) {
            throw new DuplicateUserException("Email is already registered");
        }

        String nextUsername = request.username() == null ? null : request.username().trim();
        if (nextUsername != null && userRepository.existsByUsernameAndIdNot(nextUsername, user.getId())) {
            throw new DuplicateUserException("Username is already registered");
        }

        boolean usernameChanged = nextUsername != null && !nextUsername.equals(user.getUsername());
        String nextPasswordHash = request.password() == null ? null : passwordHashService.hash(request.password());

        user.updateProfile(
                nextEmail,
                nextUsername,
                nextPasswordHash,
                request.bio(),
                request.image(),
                request.image() != null,
                Instant.now()
        );
        UserEntity saved = userRepository.saveAndFlush(user);

        if (usernameChanged) {
            articleRepository.updateAuthorUsernameByAuthorId(saved.getId(), saved.getUsername());
            commentRepository.updateAuthorUsernameByAuthorId(saved.getId(), saved.getUsername());
        }

        String token = jwtAuthService.issueToken(saved.getId(), saved.getUsername());
        return mapper.toUserResponse(saved, token);
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
