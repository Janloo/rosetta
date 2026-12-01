package dev.rosetta.realworld.controller;

import dev.rosetta.realworld.dto.LoginUserRequest;
import dev.rosetta.realworld.dto.RegisterUserRequest;
import dev.rosetta.realworld.dto.UpdateUserRequest;
import dev.rosetta.realworld.dto.UserResponse;
import dev.rosetta.realworld.service.JwtAuthService;
import dev.rosetta.realworld.service.JwtAuthService.AuthenticatedUser;
import dev.rosetta.realworld.service.UserService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class UserController {

    private final UserService userService;
    private final JwtAuthService jwtAuthService;

    public UserController(UserService userService, JwtAuthService jwtAuthService) {
        this.userService = userService;
        this.jwtAuthService = jwtAuthService;
    }

    @PostMapping("/api/users")
    public ResponseEntity<UserResponse> register(@Valid @RequestBody RegisterUserRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(userService.register(request));
    }

    @PostMapping("/api/users/login")
    public ResponseEntity<UserResponse> login(@Valid @RequestBody LoginUserRequest request) {
        return ResponseEntity.ok(userService.login(request));
    }

    @GetMapping("/api/user")
    public ResponseEntity<UserResponse> getCurrentUser(
            @RequestHeader(value = "Authorization", required = false) String authorization
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(userService.getCurrentUser(auth));
    }

    @PutMapping("/api/user")
    public ResponseEntity<UserResponse> updateCurrentUser(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody UpdateUserRequest request
    ) {
        AuthenticatedUser auth = jwtAuthService.requireUser(authorization);
        return ResponseEntity.ok(userService.updateCurrentUser(auth, request));
    }
}
