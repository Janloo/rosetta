package dev.rosetta.compiler.ast;

import java.util.List;
import java.util.Objects;

public sealed interface PatternAst permits
        PatternAst.VariantPat,
        PatternAst.LiteralPat,
        PatternAst.WildcardPat {

    record VariantPat(String name, boolean hasParens, List<String> bindings) implements PatternAst {
        public VariantPat {
            Objects.requireNonNull(name, "name");
            bindings = bindings == null ? List.of() : List.copyOf(bindings);
        }
    }

    record LiteralPat(LiteralAst literal) implements PatternAst {
        public LiteralPat {
            Objects.requireNonNull(literal, "literal");
        }
    }

    record WildcardPat() implements PatternAst {
    }
}
