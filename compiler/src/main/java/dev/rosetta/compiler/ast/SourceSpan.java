package dev.rosetta.compiler.ast;

public record SourceSpan(int line, int col) {
    public static final SourceSpan SYNTHETIC = new SourceSpan(1, 1);
}
