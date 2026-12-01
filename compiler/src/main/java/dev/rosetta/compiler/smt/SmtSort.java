package dev.rosetta.compiler.smt;

import java.util.List;
import java.util.Objects;

/**
 * Decidable first-order SMT sorts used by Rosetta's compile-time verification engine.
 */
public sealed interface SmtSort permits
        SmtSort.BoolSort,
        SmtSort.IntSort,
        SmtSort.RealSort,
        SmtSort.StrSort,
        SmtSort.EnumSort {

    BoolSort BOOL = new BoolSort();
    IntSort INT = new IntSort();
    RealSort REAL = new RealSort();
    StrSort STR = new StrSort();

    record BoolSort() implements SmtSort {
    }

    record IntSort() implements SmtSort {
    }

    record RealSort() implements SmtSort {
    }

    record StrSort() implements SmtSort {
    }

    record EnumSort(String name, List<String> variants) implements SmtSort {
        public EnumSort {
            Objects.requireNonNull(name, "name");
            variants = List.copyOf(variants);
        }
    }

    default String smtLib2Name() {
        return switch (this) {
            case BoolSort ignored -> "Bool";
            case IntSort ignored -> "Int";
            case RealSort ignored -> "Real";
            case StrSort ignored -> "String";
            case EnumSort en -> sanitizeSymbol(en.name());
        };
    }

    static String sanitizeSymbol(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '$') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.toString();
    }
}
