package dev.rosetta.compiler.syntax;

public enum TokenKind {
    IDENT,
    INT,
    DEC,
    STRING,

    AT,          // @
    LBRACE,      // {
    RBRACE,      // }
    LBRACKET,    // [
    RBRACKET,    // ]
    LPAREN,      // (
    RPAREN,      // )
    COLON,       // :
    COMMA,       // ,
    DOT,         // .
    DOT_DOT,     // ..
    ELLIPSIS,    // ...
    ARROW,       // ->
    PIPE,        // |
    OR_OR,       // ||
    AND_AND,     // &&
    EQ,          // =
    EQ_EQ,       // ==
    BANG,        // !
    BANG_EQ,     // !=
    LT,          // <
    LT_EQ,       // <=
    GT,          // >
    GT_EQ,       // >=
    PLUS,        // +
    MINUS,       // -
    STAR,        // *
    SLASH,       // /
    PERCENT,     // %
    TILDE,       // ~
    UNDERSCORE,  // _

    EOF
}
