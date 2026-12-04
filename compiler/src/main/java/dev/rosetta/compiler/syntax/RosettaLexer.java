package dev.rosetta.compiler.syntax;

import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic zero-ambiguity lexer for Rosetta v0.1 canonical sources.
 */
public final class RosettaLexer {

    private final String sourceName;
    private final String src;
    private final int len;
    private int pos = 0;
    private int line = 1;
    private int col = 1;

    public RosettaLexer(String src) {
        this("module", src);
    }

    public RosettaLexer(String sourceName, String src) {
        this.sourceName = sourceName == null ? "module" : sourceName;
        this.src = src == null ? "" : src;
        this.len = this.src.length();
    }

    public static List<Token> tokenize(String src) {
        return new RosettaLexer("module", src).lexAll();
    }

    public static List<Token> tokenize(String sourceName, String src) {
        return new RosettaLexer(sourceName, src).lexAll();
    }

    public List<Token> lexAll() {
        List<Token> tokens = new ArrayList<>();
        while (true) {
            skipWhitespaceAndComments();
            if (pos >= len) {
                tokens.add(new Token(TokenKind.EOF, "<eof>", line, col));
                return List.copyOf(tokens);
            }
            int startLine = line;
            int startCol = col;
            char c = src.charAt(pos);

            if (isIdentStart(c)) {
                tokens.add(readIdentOrUnderscore(startLine, startCol));
                continue;
            }
            if (c >= '0' && c <= '9') {
                tokens.add(readNumber(startLine, startCol));
                continue;
            }
            if (c == '"') {
                tokens.add(readString(startLine, startCol));
                continue;
            }

            switch (c) {
                case '@' -> {
                    advance();
                    tokens.add(new Token(TokenKind.AT, "@", startLine, startCol));
                }
                case '{' -> {
                    advance();
                    tokens.add(new Token(TokenKind.LBRACE, "{", startLine, startCol));
                }
                case '}' -> {
                    advance();
                    tokens.add(new Token(TokenKind.RBRACE, "}", startLine, startCol));
                }
                case '[' -> {
                    advance();
                    tokens.add(new Token(TokenKind.LBRACKET, "[", startLine, startCol));
                }
                case ']' -> {
                    advance();
                    tokens.add(new Token(TokenKind.RBRACKET, "]", startLine, startCol));
                }
                case '(' -> {
                    advance();
                    tokens.add(new Token(TokenKind.LPAREN, "(", startLine, startCol));
                }
                case ')' -> {
                    advance();
                    tokens.add(new Token(TokenKind.RPAREN, ")", startLine, startCol));
                }
                case ':' -> {
                    advance();
                    tokens.add(new Token(TokenKind.COLON, ":", startLine, startCol));
                }
                case ',' -> {
                    advance();
                    tokens.add(new Token(TokenKind.COMMA, ",", startLine, startCol));
                }
                case '+' -> {
                    advance();
                    tokens.add(new Token(TokenKind.PLUS, "+", startLine, startCol));
                }
                case '*' -> {
                    advance();
                    tokens.add(new Token(TokenKind.STAR, "*", startLine, startCol));
                }
                case '/' -> {
                    advance();
                    tokens.add(new Token(TokenKind.SLASH, "/", startLine, startCol));
                }
                case '%' -> {
                    advance();
                    tokens.add(new Token(TokenKind.PERCENT, "%", startLine, startCol));
                }
                case '~' -> {
                    if (peek(1) == '>') {
                        throw syntaxError(startLine, startCol, "valid_operator", "~>");
                    }
                    advance();
                    tokens.add(new Token(TokenKind.TILDE, "~", startLine, startCol));
                }
                case '-' -> {
                    if (peek(1) == '>') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.ARROW, "->", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.MINUS, "-", startLine, startCol));
                    }
                }
                case '.' -> {
                    if (peek(1) == '.' && peek(2) == '.') {
                        advance();
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.ELLIPSIS, "...", startLine, startCol));
                    } else if (peek(1) == '.') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.DOT_DOT, "..", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.DOT, ".", startLine, startCol));
                    }
                }
                case '|' -> {
                    if (peek(1) == '>') {
                        throw syntaxError(startLine, startCol, "valid_operator", "|>");
                    }
                    if (peek(1) == '|') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.OR_OR, "||", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.PIPE, "|", startLine, startCol));
                    }
                }
                case '&' -> {
                    if (peek(1) == '&') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.AND_AND, "&&", startLine, startCol));
                    } else {
                        throw syntaxError(startLine, startCol, "&&", "&");
                    }
                }
                case '=' -> {
                    if (peek(1) == '=') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.EQ_EQ, "==", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.EQ, "=", startLine, startCol));
                    }
                }
                case '!' -> {
                    if (peek(1) == '=') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.BANG_EQ, "!=", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.BANG, "!", startLine, startCol));
                    }
                }
                case '<' -> {
                    if (peek(1) == '=') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.LT_EQ, "<=", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.LT, "<", startLine, startCol));
                    }
                }
                case '>' -> {
                    if (peek(1) == '=') {
                        advance();
                        advance();
                        tokens.add(new Token(TokenKind.GT_EQ, ">=", startLine, startCol));
                    } else {
                        advance();
                        tokens.add(new Token(TokenKind.GT, ">", startLine, startCol));
                    }
                }
                default -> throw syntaxError(startLine, startCol, "token", String.valueOf(c));
            }
        }
    }

    private void skipWhitespaceAndComments() {
        while (pos < len) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                advance();
                continue;
            }
            if (c == '/' && peek(1) == '/') {
                while (pos < len && src.charAt(pos) != '\n') {
                    advance();
                }
                continue;
            }
            break;
        }
    }

    private Token readIdentOrUnderscore(int startLine, int startCol) {
        int start = pos;
        while (pos < len && isIdentPart(src.charAt(pos))) {
            advance();
        }
        String text = src.substring(start, pos);
        if ("_".equals(text)) {
            return new Token(TokenKind.UNDERSCORE, "_", startLine, startCol);
        }
        return new Token(TokenKind.IDENT, text, startLine, startCol);
    }

    private Token readNumber(int startLine, int startCol) {
        int start = pos;
        if (src.charAt(pos) == '0' && peek(1) >= '0' && peek(1) <= '9') {
            throw syntaxError(startLine, startCol, "number_no_leading_zero", src.substring(pos, pos + 2));
        }
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
            advance();
        }
        if (pos < len && src.charAt(pos) == '.' && peek(1) >= '0' && peek(1) <= '9') {
            advance();
            while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                advance();
            }
            return new Token(TokenKind.DEC, src.substring(start, pos), startLine, startCol);
        }
        return new Token(TokenKind.INT, src.substring(start, pos), startLine, startCol);
    }

    private Token readString(int startLine, int startCol) {
        advance(); // opening '"'
        StringBuilder sb = new StringBuilder();
        while (pos < len) {
            char c = src.charAt(pos);
            if (c == '"') {
                advance();
                return new Token(TokenKind.STRING, sb.toString(), startLine, startCol);
            }
            if (c == '\n' || c == '\r') {
                throw syntaxError(startLine, startCol, "closing_quote", "newline");
            }
            if (c == '\\') {
                advance();
                if (pos >= len) {
                    throw syntaxError(startLine, startCol, "escape_char", "<eof>");
                }
                char esc = src.charAt(pos);
                advance();
                switch (esc) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > len) {
                            throw syntaxError(line, col, "4_hex_digits", "<eof>");
                        }
                        String hex = src.substring(pos, pos + 4);
                        try {
                            int codePoint = Integer.parseInt(hex, 16);
                            sb.append((char) codePoint);
                        } catch (NumberFormatException ex) {
                            throw syntaxError(line, col, "4_hex_digits", hex);
                        }
                        for (int i = 0; i < 4; i++) {
                            advance();
                        }
                    }
                    case '.', 'd', 'D', 's', 'S', 'w', 'W', '-', '+', '*', '?', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> {
                        sb.append('\\').append(esc);
                    }
                    default -> throw syntaxError(line, col, "valid_escape", "\\" + esc);
                }
            } else {
                sb.append(c);
                advance();
            }
        }
        throw syntaxError(startLine, startCol, "closing_quote", "<eof>");
    }

    private char peek(int offset) {
        int idx = pos + offset;
        return idx < len ? src.charAt(idx) : '\0';
    }

    private void advance() {
        if (pos < len) {
            char c = src.charAt(pos++);
            if (c == '\n') {
                line++;
                col = 1;
            } else {
                col++;
            }
        }
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private RosettaCompileException syntaxError(int errLine, int errCol, String expected, String got) {
        return new RosettaCompileException(
                CompilerDiagnostics.parseError(sourceName, errLine, errCol, expected, got)
        );
    }
}
