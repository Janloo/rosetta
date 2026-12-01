package dev.rosetta.compiler.ast;

import java.math.BigDecimal;
import java.util.Objects;

public sealed interface LiteralAst permits LiteralAst.BoolLit, LiteralAst.IntLit, LiteralAst.DecLit, LiteralAst.StrLit {

    record BoolLit(boolean value) implements LiteralAst {
    }

    record IntLit(long value, String raw) implements LiteralAst {
        public IntLit {
            raw = raw == null ? Long.toString(value) : raw;
        }
    }

    record DecLit(BigDecimal value, String raw) implements LiteralAst {
        public DecLit {
            Objects.requireNonNull(value, "value");
            raw = raw == null ? value.toPlainString() : raw;
        }
    }

    record StrLit(String value) implements LiteralAst {
        public StrLit {
            Objects.requireNonNull(value, "value");
        }
    }
}
