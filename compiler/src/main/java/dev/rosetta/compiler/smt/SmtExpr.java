package dev.rosetta.compiler.smt;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * Typed quantifier-free SMT formula AST ({@code QF_LIA + QF_LRA + Bool + Enum + StrLen}).
 */
public sealed interface SmtExpr permits
        SmtExpr.BoolLit,
        SmtExpr.IntLit,
        SmtExpr.RealLit,
        SmtExpr.StrLit,
        SmtExpr.EnumLit,
        SmtExpr.Var,
        SmtExpr.Not,
        SmtExpr.And,
        SmtExpr.Or,
        SmtExpr.Ite,
        SmtExpr.Cmp,
        SmtExpr.Arith,
        SmtExpr.Neg,
        SmtExpr.StrLen,
        SmtExpr.NonlinearTerm {

    SmtExpr TRUE = new BoolLit(true);
    SmtExpr FALSE = new BoolLit(false);

    record BoolLit(boolean value) implements SmtExpr {
    }

    record IntLit(long value) implements SmtExpr {
    }

    record RealLit(BigDecimal value) implements SmtExpr {
        public RealLit {
            Objects.requireNonNull(value, "value");
        }
    }

    record StrLit(String value, boolean sensitiveRedacted) implements SmtExpr {
        public StrLit {
            Objects.requireNonNull(value, "value");
        }

        public StrLit(String value) {
            this(value, false);
        }
    }

    record EnumLit(String enumName, String variant) implements SmtExpr {
        public EnumLit {
            Objects.requireNonNull(enumName, "enumName");
            Objects.requireNonNull(variant, "variant");
        }
    }

    record Var(String name, SmtSort sort) implements SmtExpr {
        public Var {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(sort, "sort");
        }
    }

    record Not(SmtExpr inner) implements SmtExpr {
        public Not {
            Objects.requireNonNull(inner, "inner");
        }
    }

    record And(List<SmtExpr> args) implements SmtExpr {
        public And {
            args = List.copyOf(args);
        }
    }

    record Or(List<SmtExpr> args) implements SmtExpr {
        public Or {
            args = List.copyOf(args);
        }
    }

    record Ite(SmtExpr cond, SmtExpr thenBranch, SmtExpr elseBranch, SmtSort sort) implements SmtExpr {
        public Ite {
            Objects.requireNonNull(cond, "cond");
            Objects.requireNonNull(thenBranch, "thenBranch");
            Objects.requireNonNull(elseBranch, "elseBranch");
            Objects.requireNonNull(sort, "sort");
        }
    }

    /**
     * Relational operator: {@code ==, !=, <, <=, >, >=}.
     */
    record Cmp(String op, SmtExpr left, SmtExpr right) implements SmtExpr {
        public Cmp {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
        }
    }

    /**
     * Linear arithmetic operator: {@code +, -, * (by scalar)}.
     */
    record Arith(String op, SmtExpr left, SmtExpr right, SmtSort sort) implements SmtExpr {
        public Arith {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
            Objects.requireNonNull(sort, "sort");
        }
    }

    record Neg(SmtExpr inner, SmtSort sort) implements SmtExpr {
        public Neg {
            Objects.requireNonNull(inner, "inner");
            Objects.requireNonNull(sort, "sort");
        }
    }

    record StrLen(SmtExpr strExpr) implements SmtExpr {
        public StrLen {
            Objects.requireNonNull(strExpr, "strExpr");
        }
    }

    /**
     * Represents non-linear arithmetic or uninterpreted terms outside decidable linear theories
     * so the solver fails closed ({@code UNKNOWN -> SMT_UNDECIDABLE}) when proof depends on them.
     */
    record NonlinearTerm(String description, SmtSort sort) implements SmtExpr {
        public NonlinearTerm {
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(sort, "sort");
        }
    }
}
