package dev.rosetta.compiler.ast;

import java.util.List;
import java.util.Objects;

public sealed interface ExprAst permits
        ExprAst.LiteralExpr,
        ExprAst.IdentExpr,
        ExprAst.ParenExpr,
        ExprAst.RecordExpr,
        ExprAst.ListExpr,
        ExprAst.IfExpr,
        ExprAst.MatchExpr,
        ExprAst.LambdaExpr,
        ExprAst.UnaryExpr,
        ExprAst.BinaryExpr,
        ExprAst.FieldAccessExpr,
        ExprAst.CallExpr {

    record FieldAssignAst(String name, ExprAst value) {
        public FieldAssignAst {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
        }
    }

    record MatchArmAst(PatternAst pattern, ExprAst body) {
        public MatchArmAst {
            Objects.requireNonNull(pattern, "pattern");
            Objects.requireNonNull(body, "body");
        }
    }

    record LiteralExpr(LiteralAst literal) implements ExprAst {
        public LiteralExpr {
            Objects.requireNonNull(literal, "literal");
        }
    }

    record IdentExpr(String name) implements ExprAst {
        public IdentExpr {
            Objects.requireNonNull(name, "name");
        }
    }

    record ParenExpr(ExprAst inner) implements ExprAst {
        public ParenExpr {
            Objects.requireNonNull(inner, "inner");
        }
    }

    record RecordExpr(ExprAst spread, List<FieldAssignAst> fields) implements ExprAst {
        public RecordExpr {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    record ListExpr(List<ExprAst> elements) implements ExprAst {
        public ListExpr {
            elements = elements == null ? List.of() : List.copyOf(elements);
        }
    }

    record IfExpr(ExprAst cond, ExprAst thenExpr, ExprAst elseExpr) implements ExprAst {
        public IfExpr {
            Objects.requireNonNull(cond, "cond");
            Objects.requireNonNull(thenExpr, "thenExpr");
            Objects.requireNonNull(elseExpr, "elseExpr");
        }
    }

    record MatchExpr(ExprAst scrutinee, List<MatchArmAst> arms) implements ExprAst {
        public MatchExpr {
            Objects.requireNonNull(scrutinee, "scrutinee");
            arms = List.copyOf(arms);
        }
    }

    record LambdaExpr(List<DeclAst.ParamDeclAst> params, ExprAst body) implements ExprAst {
        public LambdaExpr {
            params = params == null ? List.of() : List.copyOf(params);
            Objects.requireNonNull(body, "body");
        }
    }

    record UnaryExpr(String op, ExprAst operand) implements ExprAst {
        public UnaryExpr {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(operand, "operand");
        }
    }

    record BinaryExpr(String op, ExprAst left, ExprAst right) implements ExprAst {
        public BinaryExpr {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
        }
    }

    record FieldAccessExpr(ExprAst target, String field) implements ExprAst {
        public FieldAccessExpr {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(field, "field");
        }
    }

    record CallExpr(ExprAst callee, List<TypeSpecAst> typeArgs, List<ExprAst> args) implements ExprAst {
        public CallExpr {
            Objects.requireNonNull(callee, "callee");
            typeArgs = typeArgs == null ? List.of() : List.copyOf(typeArgs);
            args = args == null ? List.of() : List.copyOf(args);
        }
    }
}
