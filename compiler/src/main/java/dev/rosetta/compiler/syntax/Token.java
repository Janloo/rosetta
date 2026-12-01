package dev.rosetta.compiler.syntax;

import dev.rosetta.compiler.ast.SourceSpan;

public record Token(TokenKind kind, String text, int line, int col) {
    public SourceSpan span() {
        return new SourceSpan(line, col);
    }

    public boolean isWord(String word) {
        return kind == TokenKind.IDENT && text.equals(word);
    }
}
