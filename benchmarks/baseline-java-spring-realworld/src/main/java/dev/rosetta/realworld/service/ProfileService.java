package dev.rosetta.realworld.service;

import dev.rosetta.realworld.domain.FollowEntity;
import dev.rosetta.realworld.domain.UserEntity;
import dev.rosetta.realworld.dto.ProfileResponse;
import dev.rosetta.realworld.exception.ProfileNotFoundException;
import dev.rosetta.realworld.exception.SelfFollowForbiddenException;
import dev.rosetta.realworld.exception.UnauthorizedException;
import dev.rosetta.realworld.mapper.RealWorldMapper;
import dev.rosetta.realworld.repository.FollowRepository;
import dev.rosetta.realworld.repository.UserRepository;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProfileService {

    private final UserRepository userRepository;
    private final FollowRepository followRepository;
    private final RealWorldMapper mapper;

    public ProfileService(
            UserRepository userRepository,
            FollowRepository followRepository,
            RealWorldMapper mapper
    ) {
        this.userRepository = userRepository;
        this.followRepository = followRepository;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public ProfileResponse getProfile(String username, Optional<AuthenticatedUser> optionalAuth) {
        UserEntity target = userRepository.findByUsername(username)
                .orElseThrow(() -> new ProfileNotFoundException(username));
        boolean following = optionalAuth
                .map(auth -> followRepository.existsByFollowerIdAndFollowedId(auth.userId(), target.getId()))
                .orElse(false);
        return mapper.toProfileResponse(target, following);
    }

    @Transactional
    public ProfileResponse follow(String username, AuthenticatedUser auth) {
        userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        UserEntity target = userRepository.findByUsername(username)
                .orElseThrow(() -> new ProfileNotFoundException(username));
        if (auth.userId().equals(target.getId())) {
            throw new SelfFollowForbiddenException();
        }
        if (!followRepository.existsByFollowerIdAndFollowedId(auth.userId(), target.getId())) {
            followRepository.saveAndFlush(FollowEntity.createNew(auth.userId(), target.getId(), Instant.now()));
        }
        return mapper.toProfileResponse(target, true);
    }

    @Transactional
    public ProfileResponse unfollow(String username, AuthenticatedUser auth) {
        userRepository.findById(auth.userId())
                .orElseThrow(() -> new UnauthorizedException("Authenticated user not found"));
        UserEntity target = userRepository.findByUsername(username)
                .orElseThrow(() -> new ProfileNotFoundException(username));
        followRepository.deleteByFollowerIdAndFollowedId(auth.userId(), target.getId());
        followRepository.flush();
        return mapper.toProfileResponse(target, false);
    }
}
