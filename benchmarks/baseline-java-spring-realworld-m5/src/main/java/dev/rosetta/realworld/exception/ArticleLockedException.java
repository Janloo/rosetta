package dev.rosetta.realworld.exception;

public class ArticleLockedException extends RuntimeException {

    private final String slug;

    public ArticleLockedException(String slug) {
        super("Article '" + slug + "' is locked");
        this.slug = slug;
    }

    public String getSlug() {
        return slug;
    }
}
