package dev.rosetta.compiler.check;

import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hir.HirLowerer;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compile-time constant propagation and SMT-lite interval/regex refinement validator ({@code stage: "SMT"}).
 */
public final class RefinementValidator {

    public sealed interface ConstVal permits ConstVal.Scalar, ConstVal.RecordMap, ConstVal.Unknown {
        record Scalar(Object value) implements ConstVal {
        }

        record RecordMap(Map<String, ConstVal> fields) implements ConstVal {
        }

        record Unknown() implements ConstVal {
            public static final Unknown INSTANCE = new Unknown();
        }
    }

    private RefinementValidator() {
    }

    public static ConstVal evalConst(ExprAst expr, Map<String, ConstVal> env) {
        return switch (expr) {
            case ExprAst.LiteralExpr lit -> new ConstVal.Scalar(HirLowerer.evalLiteral(lit.literal()));
            case ExprAst.IdentExpr id -> env.getOrDefault(id.name(), ConstVal.Unknown.INSTANCE);
            case ExprAst.ParenExpr p -> evalConst(p.inner(), env);
            case ExprAst.UnaryExpr un -> {
                ConstVal inner = evalConst(un.operand(), env);
                if (inner instanceof ConstVal.Scalar(Object v)) {
                    if ("-".equals(un.op())) {
                        if (v instanceof Integer i) yield new ConstVal.Scalar(-i);
                        if (v instanceof Long l) yield new ConstVal.Scalar(-l);
                        if (v instanceof BigDecimal bd) yield new ConstVal.Scalar(bd.negate());
                    } else if ("!".equals(un.op()) && v instanceof Boolean b) {
                        yield new ConstVal.Scalar(!b);
                    }
                }
                yield ConstVal.Unknown.INSTANCE;
            }
            case ExprAst.BinaryExpr bin -> evalBinaryConst(bin, env);
            case ExprAst.RecordExpr rec -> {
                Map<String, ConstVal> map = new LinkedHashMap<>();
                if (rec.spread() != null && evalConst(rec.spread(), env) instanceof ConstVal.RecordMap base) {
                    map.putAll(base.fields());
                }
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    map.put(fa.name(), evalConst(fa.value(), env));
                }
                yield new ConstVal.RecordMap(Map.copyOf(map));
            }
            case ExprAst.FieldAccessExpr fa -> {
                if (evalConst(fa.target(), env) instanceof ConstVal.RecordMap rm) {
                    yield rm.fields().getOrDefault(fa.field(), ConstVal.Unknown.INSTANCE);
                }
                yield ConstVal.Unknown.INSTANCE;
            }
            default -> ConstVal.Unknown.INSTANCE;
        };
    }

    private static ConstVal evalBinaryConst(ExprAst.BinaryExpr bin, Map<String, ConstVal> env) {
        ConstVal l = evalConst(bin.left(), env);
        ConstVal r = evalConst(bin.right(), env);
        if (!(l instanceof ConstVal.Scalar(Object lv)) || !(r instanceof ConstVal.Scalar(Object rv))) {
            return ConstVal.Unknown.INSTANCE;
        }
        if ("+".equals(bin.op()) && lv instanceof String ls && rv instanceof String rs) {
            return new ConstVal.Scalar(ls + rs);
        }
        if (lv instanceof Number ln && rv instanceof Number rn) {
            if (lv instanceof BigDecimal || rv instanceof BigDecimal) {
                BigDecimal a = toBigDec(ln);
                BigDecimal b = toBigDec(rn);
                return switch (bin.op()) {
                    case "+" -> new ConstVal.Scalar(a.add(b));
                    case "-" -> new ConstVal.Scalar(a.subtract(b));
                    case "*" -> new ConstVal.Scalar(a.multiply(b));
                    case ">" -> new ConstVal.Scalar(a.compareTo(b) > 0);
                    case ">=" -> new ConstVal.Scalar(a.compareTo(b) >= 0);
                    case "<" -> new ConstVal.Scalar(a.compareTo(b) < 0);
                    case "<=" -> new ConstVal.Scalar(a.compareTo(b) <= 0);
                    case "==" -> new ConstVal.Scalar(a.compareTo(b) == 0);
                    case "!=" -> new ConstVal.Scalar(a.compareTo(b) != 0);
                    default -> ConstVal.Unknown.INSTANCE;
                };
            }
            long a = ln.longValue();
            long b = rn.longValue();
            return switch (bin.op()) {
                case "+" -> new ConstVal.Scalar(a + b);
                case "-" -> new ConstVal.Scalar(a - b);
                case "*" -> new ConstVal.Scalar(a * b);
                case ">" -> new ConstVal.Scalar(a > b);
                case ">=" -> new ConstVal.Scalar(a >= b);
                case "<" -> new ConstVal.Scalar(a < b);
                case "<=" -> new ConstVal.Scalar(a <= b);
                case "==" -> new ConstVal.Scalar(a == b);
                case "!=" -> new ConstVal.Scalar(a != b);
                default -> ConstVal.Unknown.INSTANCE;
            };
        }
        return ConstVal.Unknown.INSTANCE;
    }

    public static void checkExprRefinement(
            String artifactName,
            String nodeId,
            String fieldPath,
            ConstVal constVal,
            HirType targetType
    ) {
        if (constVal instanceof ConstVal.Unknown) {
            return;
        }
        switch (targetType) {
            case HirType.PrimType prim -> {
                if (constVal instanceof ConstVal.Scalar(Object val)) {
                    validateScalarRefinement(artifactName, nodeId, fieldPath, val, prim.kind(), prim.refinement());
                }
            }
            case HirType.OptType opt -> checkExprRefinement(artifactName, nodeId, fieldPath, constVal, opt.element());
            case HirType.RecordType rec -> {
                if (constVal instanceof ConstVal.RecordMap rm) {
                    for (FieldSpec fs : rec.fields()) {
                        ConstVal fv = rm.fields().get(fs.name());
                        if (fv != null) {
                            String subPath = fieldPath.isEmpty() ? fs.name() : fieldPath + "." + fs.name();
                            checkExprRefinement(artifactName, nodeId, subPath, fv, fs.type());
                        }
                    }
                }
            }
            default -> {
            }
        }
    }

    private static void validateScalarRefinement(
            String artifactName,
            String nodeId,
            String fieldPath,
            Object val,
            PrimKind kind,
            RefinementSpec ref
    ) {
        if (ref == null || ref.isEmpty() || val == null) {
            return;
        }
        String path = fieldPath.isEmpty() ? nodeId : fieldPath;
        if (kind == PrimKind.STR && val instanceof String s) {
            if (ref.minLen() != null && s.length() < ref.minLen()) {
                fail(artifactName, nodeId, path, "len>=" + ref.minLen(), s);
            }
            if (ref.maxLen() != null && s.length() > ref.maxLen()) {
                fail(artifactName, nodeId, path, "len<=" + ref.maxLen(), s);
            }
            if (ref.compiledPattern() != null && !ref.compiledPattern().matcher(s).matches()) {
                fail(artifactName, nodeId, path, "~" + ref.regex(), s);
            }
        } else if (kind == PrimKind.INT && val instanceof Number n) {
            long lv = n.longValue();
            if (ref.minInt() != null && lv < ref.minInt()) {
                fail(artifactName, nodeId, path, ">=" + ref.minInt(), lv);
            }
            if (ref.maxInt() != null && lv > ref.maxInt()) {
                fail(artifactName, nodeId, path, "<=" + ref.maxInt(), lv);
            }
        } else if (kind == PrimKind.DEC && val instanceof Number n) {
            BigDecimal bd = toBigDec(n);
            if (ref.minDec() != null && bd.compareTo(ref.minDec()) < 0) {
                fail(artifactName, nodeId, path, ">=" + ref.minDec().toPlainString(), n);
            }
            if (ref.exclusiveMinDec() != null && bd.compareTo(ref.exclusiveMinDec()) <= 0) {
                fail(artifactName, nodeId, path, ">" + ref.exclusiveMinDec().toPlainString(), n);
            }
            if (ref.maxDec() != null && bd.compareTo(ref.maxDec()) > 0) {
                fail(artifactName, nodeId, path, "<=" + ref.maxDec().toPlainString(), n);
            }
            if (ref.exclusiveMaxDec() != null && bd.compareTo(ref.exclusiveMaxDec()) >= 0) {
                fail(artifactName, nodeId, path, "<" + ref.exclusiveMaxDec().toPlainString(), n);
            }
        }
    }

    private static BigDecimal toBigDec(Number n) {
        if (n instanceof BigDecimal bd) {
            return bd;
        }
        if (n instanceof Integer || n instanceof Long) {
            return BigDecimal.valueOf(n.longValue());
        }
        return new BigDecimal(n.toString());
    }

    private static void fail(String art, String node, String field, String pred, Object val) {
        throw new RosettaCompileException(
                CompilerDiagnostics.staticRefinementViolation(
                        art, node, field, pred, val, Map.of(field, val)
                )
        );
    }
}
