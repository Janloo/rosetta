package dev.rosetta.realworld.exception;

public class ProfileNotFoundException extends RuntimeException {

    public ProfileNotFoundException(String username) {
        super("Profile not found: " + username);
    }
}
