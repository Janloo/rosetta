package dev.rosetta.realworld.controller;

import dev.rosetta.realworld.dto.ProfileResponse;
import dev.rosetta.realworld.service.JwtAuthService;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import dev.rosetta.realworld.service.ProfileService;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Optional;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/profiles/{username}")
public class ProfileController {

    private final ProfileService profileService;
    private final JwtAuthService jwtAuthService;

    public ProfileController(ProfileService profileService, JwtAuthService jwtAuthService) {
        this.profileService = profileService;
        this.jwtAuthService = jwtAuthService;
    }

    @GetMapping
    public ResponseEntity<ProfileResponse> getProfile(
            @PathVariable @Size(min = 1, max = 40) @Pattern(regexp = "^[A-Za-z0-9._-]+$") String username,
            @RequestHeader(value = "Authorization", required = false) String authorization
    ) {
        Optional<AuthenticatedUser> auth = jwtAuthService.optionalUser(authorization);
        return ResponseEntity.ok(profileService.getProfile(username, auth));
    }

    @PostMapping("/follow")
    public ResponseEntity<ProfileResponse> follow(
            @PathVariable @Size(min = 1, max = 40) @Pattern(regexp = "^[A-Za-z0-9._-]+$") String username,
            @RequestHeader(value = "Authorization", required = false) String authorization
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(profileService.follow(username, auth));
    }

    @DeleteMapping("/follow")
    public ResponseEntity<ProfileResponse> unfollow(
            @PathVariable @Size(min = 1, max = 40) @Pattern(regexp = "^[A-Za-z0-9._-]+$") String username,
            @RequestHeader(value = "Authorization", required = false) String authorization
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(profileService.unfollow(username, auth));
    }
}
