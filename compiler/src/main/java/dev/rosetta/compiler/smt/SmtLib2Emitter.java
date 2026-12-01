package dev.rosetta.compiler.smt;

import dev.rosetta.compiler.smt.SmtObligation.ObligationKind;
import dev.rosetta.runtime.core.Sensitivity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Emits standard SMT-LIB 2.6 ({@code .smt2}) scripts from {@link SmtObligation}s with
 * mandatory GDPR literal sanitization ({@code <REDACTED:SECRET>} / {@code <REDACTED:PII>}).
 */
public final class SmtLib2Emitter {

    private SmtLib2Emitter() {
    }

    public static String emitModuleBundle(String moduleName, List<SmtObligation> obligations) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("; Rosetta v0.2 Formal Verification Bundle (SMT-LIB 2.6)\n");
        sb.append("; Module: ").append(moduleName).append(" | Obligations: ").append(obligations.size()).append('\n');
        sb.append("; GDPR Art. 25 Compliance: @pii/@secret/@sensitive literals scrubbed.\n\n");
        sb.append("(set-logic ALL)\n");

        for (int i = 0; i < obligations.size(); i++) {
            SmtObligation ob = obligations.get(i);
            sb.append("\n; --- VC #").append(i + 1).append(": ")
                    .append(ob.artifactName()).append('#').append(ob.nodeId())
                    .append(" [").append(ob.kind()).append("] ")
                    .append(sanitizeComment(ob.description())).append(" ---\n");
            sb.append("(push 1)\n");
            appendObligationBody(sb, ob);
            sb.append("(check-sat)\n");
            sb.append("(pop 1)\n");
        }
        return sb.toString();
    }

    public static String emitSingleObligation(SmtObligation ob) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("(set-logic ALL)\n");
        sb.append("(set-option :produce-models true)\n");
        appendObligationBody(sb, ob);
        sb.append("(check-sat)\n");
        sb.append("(get-model)\n");
        return sb.toString();
    }

    private static void appendObligationBody(StringBuilder sb, SmtObligation ob) {
        Map<String, SmtSort.EnumSort> enums = new LinkedHashMap<>();
        for (SmtSort sort : ob.declarations().values()) {
            if (sort instanceof SmtSort.EnumSort en) {
                enums.putIfAbsent(en.name(), en);
            }
        }
        for (SmtSort.EnumSort en : enums.values()) {
            String tName = en.smtLib2Name();
            sb.append("(declare-datatypes ((").append(tName).append(" 0)) ((");
            for (int i = 0; i < en.variants().size(); i++) {
                if (i > 0) sb.append(' ');
                sb.append('(').append(SmtSort.sanitizeSymbol(en.variants().get(i))).append(')');
            }
            sb.append(")))\n");
        }

        for (Map.Entry<String, SmtSort> decl : ob.declarations().entrySet()) {
            String sym = SmtSort.sanitizeSymbol(decl.getKey());
            Sensitivity sens = ob.sensitivities().getOrDefault(decl.getKey(), Sensitivity.NONE);
            if (SmtObligation.requiresGdprRedaction(sens)) {
                sb.append("; @").append(sens.name().toLowerCase()).append(" symbolic var ").append(sym).append('\n');
            }
            sb.append("(declare-const ").append(sym).append(' ').append(decl.getValue().smtLib2Name()).append(")\n");
        }

        for (SmtExpr hyp : ob.assumptions()) {
            sb.append("(assert ").append(emitExpr(hyp, ob.sensitivities())).append(")\n");
        }

        if (ob.kind() == ObligationKind.GUARD_REACHABILITY) {
            sb.append("(assert ").append(emitExpr(ob.goal(), ob.sensitivities())).append(")\n");
        } else {
            sb.append("(assert (not ").append(emitExpr(ob.goal(), ob.sensitivities())).append("))\n");
        }
    }

    public static String emitExpr(SmtExpr expr, Map<String, Sensitivity> sensitivities) {
        return switch (expr) {
            case SmtExpr.BoolLit b -> b.value() ? "true" : "false";
            case SmtExpr.IntLit i -> i.value() < 0 ? "(- " + (-i.value()) + ")" : Long.toString(i.value());
            case SmtExpr.RealLit r -> {
                String plain = r.value().stripTrailingZeros().toPlainString();
                if (!plain.contains(".")) {
                    plain = plain + ".0";
                }
                yield plain.startsWith("-") ? "(- " + plain.substring(1) + ")" : plain;
            }
            case SmtExpr.StrLit s -> {
                String safe = s.sensitiveRedacted() ? "<REDACTED:SENSITIVE>" : s.value();
                yield "\"" + safe.replace("\"", "\"\"") + "\"";
            }
            case SmtExpr.EnumLit en -> SmtSort.sanitizeSymbol(en.variant());
            case SmtExpr.Var v -> SmtSort.sanitizeSymbol(v.name());
            case SmtExpr.Not n -> "(not " + emitExpr(n.inner(), sensitivities) + ")";
            case SmtExpr.And a -> {
                if (a.args().isEmpty()) yield "true";
                if (a.args().size() == 1) yield emitExpr(a.args().get(0), sensitivities);
                StringBuilder sb = new StringBuilder("(and");
                for (SmtExpr item : a.args()) {
                    sb.append(' ').append(emitExpr(item, sensitivities));
                }
                yield sb.append(')').toString();
            }
            case SmtExpr.Or o -> {
                if (o.args().isEmpty()) yield "false";
                if (o.args().size() == 1) yield emitExpr(o.args().get(0), sensitivities);
                StringBuilder sb = new StringBuilder("(or");
                for (SmtExpr item : o.args()) {
                    sb.append(' ').append(emitExpr(item, sensitivities));
                }
                yield sb.append(')').toString();
            }
            case SmtExpr.Ite ite -> "(ite " + emitExpr(ite.cond(), sensitivities)
                    + " " + emitExpr(ite.thenBranch(), sensitivities)
                    + " " + emitExpr(ite.elseBranch(), sensitivities) + ")";
            case SmtExpr.Cmp cmp -> {
                if ("==".equals(cmp.op()) || "!=".equals(cmp.op())) {
                    // Scrub RHS/LHS string literal if compared against a sensitive variable!
                    boolean sens = isSensitiveOperand(cmp.left(), sensitivities)
                            || isSensitiveOperand(cmp.right(), sensitivities);
                    String lhs = emitOperandScrubbed(cmp.left(), sensitivities, sens);
                    String rhs = emitOperandScrubbed(cmp.right(), sensitivities, sens);
                    yield "==".equals(cmp.op())
                            ? "(= " + lhs + " " + rhs + ")"
                            : "(not (= " + lhs + " " + rhs + "))";
                }
                yield "(" + cmp.op() + " " + emitExpr(cmp.left(), sensitivities)
                        + " " + emitExpr(cmp.right(), sensitivities) + ")";
            }
            case SmtExpr.Arith ar -> "(" + ar.op() + " " + emitExpr(ar.left(), sensitivities)
                    + " " + emitExpr(ar.right(), sensitivities) + ")";
            case SmtExpr.Neg neg -> "(- " + emitExpr(neg.inner(), sensitivities) + ")";
            case SmtExpr.StrLen len -> {
                if (len.strExpr() instanceof SmtExpr.StrLit s && s.sensitiveRedacted()) {
                    yield "0";
                }
                yield "(str.len " + emitExpr(len.strExpr(), sensitivities) + ")";
            }
            case SmtExpr.NonlinearTerm nl -> SmtSort.sanitizeSymbol("nonlinear$" + nl.description());
        };
    }

    private static boolean isSensitiveOperand(SmtExpr expr, Map<String, Sensitivity> sensitivities) {
        if (expr instanceof SmtExpr.Var v) {
            return SmtObligation.requiresGdprRedaction(sensitivities.get(v.name()));
        }
        return false;
    }

    private static String emitOperandScrubbed(
            SmtExpr expr,
            Map<String, Sensitivity> sensitivities,
            boolean forceRedactStrLit
    ) {
        if (forceRedactStrLit && expr instanceof SmtExpr.StrLit) {
            return "\"<REDACTED:SENSITIVE>\"";
        }
        return emitExpr(expr, sensitivities);
    }

    private static String sanitizeComment(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ');
    }
}
