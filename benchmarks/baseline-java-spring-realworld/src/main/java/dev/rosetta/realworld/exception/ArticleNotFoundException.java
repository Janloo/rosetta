package dev.rosetta.realworld.exception;

public class ArticleNotFoundException extends RuntimeException {

    public ArticleNotFoundException(String slug) {
        super("Article not found: " + slug);
    }
}
