package dev.rosetta.compiler.syntax;

import dev.rosetta.compiler.ast.DeclAst.AnnotationAst;
import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.FieldDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.OracleAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortOpAst;
import dev.rosetta.compiler.ast.DeclAst.SchemaDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyStmtAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.DeclAst.VariantDeclAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.ast.TypeSpecAst.ConstraintAst;

import java.util.List;
import java.util.Objects;

/**
 * Canonical 2-space LF ({@code \n}) pretty-printer enforcing Rosetta's {@code 1-intent = 1-canonical-form} rule.
 */
public final class CanonicalFormatter {

    private CanonicalFormatter() {
    }

    public static String format(ModuleAst module) {
        Objects.requireNonNull(module, "module");
        StringBuilder sb = new StringBuilder(1024);
        sb.append("module ").append(module.name()).append('\n');

        for (SchemaDeclAst schema : module.schemas()) {
            sb.append('\n');
            formatBlockAnnotations(sb, schema.annotations());
            sb.append("schema ").append(schema.name());
            if (schema.aliasForm()) {
                sb.append(" = ");
                formatTypeSpec(sb, schema.aliasType());
                sb.append('\n');
            } else {
                sb.append(" {\n");
                List<FieldDeclAst> fields = schema.blockFields();
                for (int i = 0; i < fields.size(); i++) {
                    sb.append("  ");
                    formatFieldDecl(sb, fields.get(i), true);
                    if (i + 1 < fields.size()) {
                        sb.append(',');
                    }
                    sb.append('\n');
                }
                sb.append("}\n");
            }
        }

        for (PortDeclAst port : module.ports()) {
            sb.append('\n');
            formatBlockAnnotations(sb, port.annotations());
            sb.append("port ").append(port.name());
            if (port.fromCoord() != null) {
                sb.append(" from ");
                formatQuotedString(sb, port.fromCoord());
            }
            sb.append(" {\n");
            for (PortOpAst op : port.ops()) {
                sb.append("  op ").append(op.name());
                if (!op.typeParams().isEmpty()) {
                    sb.append('[').append(String.join(", ", op.typeParams())).append(']');
                }
                sb.append('(');
                formatParamList(sb, op.params());
                sb.append(") -> ");
                formatTypeSpec(sb, op.returnType());
                if (!op.errorVariants().isEmpty()) {
                    sb.append(" ! ");
                    for (int i = 0; i < op.errorVariants().size(); i++) {
                        if (i > 0) {
                            sb.append(" | ");
                        }
                        formatVariantDecl(sb, op.errorVariants().get(i));
                    }
                }
                sb.append('\n');
            }
            sb.append("}\n");
        }

        for (PolicyDeclAst policy : module.policies()) {
            sb.append('\n');
            formatBlockAnnotations(sb, policy.annotations());
            sb.append("policy ").append(policy.name());
            if (!policy.params().isEmpty()) {
                sb.append('(');
                formatParamList(sb, policy.params());
                sb.append(')');
            }
            sb.append(" {\n");
            for (ErrorArmAst arm : policy.arms()) {
                sb.append("  | ");
                formatPattern(sb, arm.pattern());
                sb.append(" -> ");
                formatExpr(sb, arm.handler());
                sb.append('\n');
            }
            sb.append("}\n");
        }

        for (ArtifactDeclAst art : module.artifacts()) {
            sb.append('\n');
            formatBlockAnnotations(sb, art.annotations());
            sb.append("artifact ").append(art.qualifiedName()).append(" [");
            sb.append(String.join(", ", art.capabilities()));
            sb.append("] -> ");
            formatTypeSpec(sb, art.returnType());
            sb.append(" {\n");

            if (art.trigger() instanceof TriggerAst.HttpTrigger http) {
                if ("*".equals(http.method()) && "*".equals(http.pathPattern())) {
                    sb.append("  on http fallback\n");
                } else {
                    sb.append("  on http ").append(http.method()).append(' ');
                    formatQuotedString(sb, http.pathPattern());
                    sb.append('\n');
                }
            } else if (art.trigger() instanceof TriggerAst.CallTrigger call) {
                sb.append("  on call(");
                formatParamList(sb, call.params());
                sb.append(")\n");
            }

            if (!art.usedPolicies().isEmpty()) {
                sb.append("  use policy ");
                for (int i = 0; i < art.usedPolicies().size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    formatPolicyRef(sb, art.usedPolicies().get(i));
                }
                sb.append('\n');
            }

            for (OracleAst oracle : art.oracles()) {
                sb.append("  ").append(oracle.kind()).append(' ');
                formatExpr(sb, oracle.expr());
                sb.append('\n');
            }

            for (NodeDeclAst node : art.nodes()) {
                sb.append("  ").append(node.id()).append(" = ");
                if (node.rhs() instanceof NodeRhsAst.GuardRhs g) {
                    sb.append("guard ");
                    formatExpr(sb, g.condition());
                    sb.append(" else ").append(g.elseError());
                } else if (node.rhs() instanceof NodeRhsAst.ExprRhs e) {
                    formatExpr(sb, e.expr());
                }
                sb.append('\n');
                for (ErrorArmAst arm : node.errorArms()) {
                    sb.append("    | ");
                    formatPattern(sb, arm.pattern());
                    sb.append(" -> ");
                    formatExpr(sb, arm.handler());
                    sb.append('\n');
                }
                for (PolicyRefAst pref : node.policyRefs()) {
                    sb.append("    | @");
                    formatPolicyRef(sb, pref);
                    sb.append('\n');
                }
            }

            sb.append("  emit ");
            formatExpr(sb, art.emitExpr());
            sb.append("\n}\n");
        }

        for (TopologyDeclAst topo : module.topologies()) {
            sb.append("\ntopology ").append(topo.name()).append(" {\n");
            for (TopologyStmtAst stmt : topo.statements()) {
                sb.append("  ");
                if (stmt instanceof TopologyStmtAst.TargetStmt t) {
                    sb.append("target ");
                    formatQuotedString(sb, t.target());
                } else if (stmt instanceof TopologyStmtAst.ServeStmt s) {
                    if (s.wildcard()) {
                        sb.append("serve *");
                    } else {
                        sb.append("serve [").append(String.join(", ", s.artifacts())).append(']');
                    }
                } else if (stmt instanceof TopologyStmtAst.BindStmt b) {
                    sb.append("bind ").append(b.portName()).append(" = ");
                    formatExpr(sb, b.provider());
                }
                sb.append('\n');
            }
            sb.append("}\n");
        }

        return sb.toString();
    }

    public static String formatTypeSpec(TypeSpecAst typeSpec) {
        StringBuilder sb = new StringBuilder();
        formatTypeSpec(sb, typeSpec);
        return sb.toString();
    }

    public static String formatExpr(ExprAst expr) {
        StringBuilder sb = new StringBuilder();
        formatExpr(sb, expr);
        return sb.toString();
    }

    public static String formatPolicyRef(PolicyRefAst pref) {
        StringBuilder sb = new StringBuilder();
        formatPolicyRef(sb, pref);
        return sb.toString();
    }

    private static void formatPolicyRef(StringBuilder sb, PolicyRefAst pref) {
        sb.append(pref.policyName());
        if (!pref.args().isEmpty()) {
            sb.append('(');
            for (int i = 0; i < pref.args().size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                formatExpr(sb, pref.args().get(i));
            }
            sb.append(')');
        }
    }

    private static void formatBlockAnnotations(StringBuilder sb, List<AnnotationAst> annotations) {
        for (AnnotationAst ann : annotations) {
            formatAnnotation(sb, ann);
            sb.append('\n');
        }
    }

    private static void formatInlineAnnotations(StringBuilder sb, List<AnnotationAst> annotations) {
        for (AnnotationAst ann : annotations) {
            formatAnnotation(sb, ann);
            sb.append(' ');
        }
    }

    private static void formatAnnotation(StringBuilder sb, AnnotationAst ann) {
        sb.append('@').append(ann.name());
        if (ann.arg() != null) {
            sb.append('(');
            formatQuotedString(sb, ann.arg());
            sb.append(')');
        }
    }

    private static void formatFieldDecl(StringBuilder sb, FieldDeclAst f, boolean includeAnnotations) {
        if (includeAnnotations) {
            formatInlineAnnotations(sb, f.annotations());
        }
        sb.append(f.name()).append(": ");
        formatTypeSpec(sb, f.type());
        if (f.defaultValue() != null) {
            sb.append(" = ");
            formatLiteral(sb, f.defaultValue());
        }
    }

    private static void formatInlineFields(StringBuilder sb, List<FieldDeclAst> fields) {
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            formatFieldDecl(sb, fields.get(i), false);
        }
    }

    private static void formatParamList(StringBuilder sb, List<ParamDeclAst> params) {
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            ParamDeclAst p = params.get(i);
            formatInlineAnnotations(sb, p.annotations());
            sb.append(p.name()).append(": ");
            formatTypeSpec(sb, p.type());
        }
    }

    private static void formatVariantDecl(StringBuilder sb, VariantDeclAst v) {
        sb.append(v.name());
        if (!v.fields().isEmpty()) {
            sb.append('(');
            formatInlineFields(sb, v.fields());
            sb.append(')');
        }
    }

    private static void formatTypeSpec(StringBuilder sb, TypeSpecAst spec) {
        switch (spec) {
            case TypeSpecAst.PrimType p -> {
                sb.append(p.name());
                if (!p.constraints().isEmpty()) {
                    sb.append('(');
                    for (int i = 0; i < p.constraints().size(); i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        formatConstraint(sb, p.constraints().get(i));
                    }
                    sb.append(')');
                }
            }
            case TypeSpecAst.ContainerType c -> {
                sb.append(c.kind()).append('[');
                for (int i = 0; i < c.args().size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    formatTypeSpec(sb, c.args().get(i));
                }
                sb.append(']');
            }
            case TypeSpecAst.PickType pk -> {
                sb.append("pick[").append(pk.baseSchema());
                for (String f : pk.fields()) {
                    sb.append(", ").append(f);
                }
                sb.append(']');
            }
            case TypeSpecAst.OmitType om -> {
                sb.append("omit[").append(om.baseSchema());
                for (String f : om.fields()) {
                    sb.append(", ").append(f);
                }
                sb.append(']');
            }
            case TypeSpecAst.ExtendType ex -> {
                sb.append("extend[");
                formatTypeSpec(sb, ex.baseType());
                sb.append(", {");
                formatInlineFields(sb, ex.extraFields());
                sb.append("}]");
            }
            case TypeSpecAst.EnumType en ->
                    sb.append("enum[").append(String.join(", ", en.variants())).append(']');
            case TypeSpecAst.UnionType un -> {
                sb.append("union { ");
                for (int i = 0; i < un.variants().size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    formatVariantDecl(sb, un.variants().get(i));
                }
                sb.append(" }");
            }
            case TypeSpecAst.InlineRecordType rec -> {
                sb.append('{');
                formatInlineFields(sb, rec.fields());
                sb.append('}');
            }
            case TypeSpecAst.RefType ref -> {
                sb.append(ref.name());
                if (!ref.typeArgs().isEmpty()) {
                    sb.append('[');
                    for (int i = 0; i < ref.typeArgs().size(); i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        formatTypeSpec(sb, ref.typeArgs().get(i));
                    }
                    sb.append(']');
                }
            }
        }
    }

    private static void formatConstraint(StringBuilder sb, ConstraintAst c) {
        switch (c) {
            case ConstraintAst.CmpConstraint cmp -> sb.append(cmp.op()).append(cmp.numberRaw());
            case ConstraintAst.RangeConstraint rng -> sb.append(rng.minRaw()).append("..").append(rng.maxRaw());
            case ConstraintAst.RegexConstraint rx -> {
                sb.append('~');
                formatQuotedString(sb, rx.pattern());
            }
        }
    }

    private static void formatExpr(StringBuilder sb, ExprAst expr) {
        switch (expr) {
            case ExprAst.LiteralExpr lit -> formatLiteral(sb, lit.literal());
            case ExprAst.IdentExpr id -> sb.append(id.name());
            case ExprAst.ParenExpr p -> {
                sb.append('(');
                formatExpr(sb, p.inner());
                sb.append(')');
            }
            case ExprAst.RecordExpr rec -> {
                sb.append('{');
                boolean hasPrev = false;
                if (rec.spread() != null) {
                    sb.append("...");
                    formatExpr(sb, rec.spread());
                    hasPrev = true;
                }
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    if (hasPrev) {
                        sb.append(", ");
                    }
                    sb.append(fa.name()).append(": ");
                    formatExpr(sb, fa.value());
                    hasPrev = true;
                }
                sb.append('}');
            }
            case ExprAst.ListExpr lst -> {
                sb.append('[');
                for (int i = 0; i < lst.elements().size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    formatExpr(sb, lst.elements().get(i));
                }
                sb.append(']');
            }
            case ExprAst.IfExpr iff -> {
                sb.append("if ");
                formatExpr(sb, iff.cond());
                sb.append(" then ");
                formatExpr(sb, iff.thenExpr());
                sb.append(" else ");
                formatExpr(sb, iff.elseExpr());
            }
            case ExprAst.MatchExpr m -> {
                sb.append("match ");
                formatExpr(sb, m.scrutinee());
                sb.append(" {");
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    sb.append(" | ");
                    formatPattern(sb, arm.pattern());
                    sb.append(" -> ");
                    formatExpr(sb, arm.body());
                }
                sb.append(" }");
            }
            case ExprAst.LambdaExpr lam -> {
                sb.append("fn(");
                formatParamList(sb, lam.params());
                sb.append(") -> ");
                formatExpr(sb, lam.body());
            }
            case ExprAst.UnaryExpr un -> {
                sb.append(un.op());
                formatExpr(sb, un.operand());
            }
            case ExprAst.BinaryExpr bin -> {
                formatExpr(sb, bin.left());
                sb.append(' ').append(bin.op()).append(' ');
                formatExpr(sb, bin.right());
            }
            case ExprAst.FieldAccessExpr fa -> {
                formatExpr(sb, fa.target());
                sb.append('.').append(fa.field());
            }
            case ExprAst.CallExpr call -> {
                formatExpr(sb, call.callee());
                if (!call.typeArgs().isEmpty()) {
                    sb.append('[');
                    for (int i = 0; i < call.typeArgs().size(); i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        formatTypeSpec(sb, call.typeArgs().get(i));
                    }
                    sb.append(']');
                }
                sb.append('(');
                for (int i = 0; i < call.args().size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    formatExpr(sb, call.args().get(i));
                }
                sb.append(')');
            }
        }
    }

    private static void formatPattern(StringBuilder sb, PatternAst pat) {
        switch (pat) {
            case PatternAst.WildcardPat ignored -> sb.append('_');
            case PatternAst.LiteralPat lit -> formatLiteral(sb, lit.literal());
            case PatternAst.VariantPat vp -> {
                sb.append(vp.name());
                if (vp.hasParens()) {
                    sb.append('(').append(String.join(", ", vp.bindings())).append(')');
                }
            }
        }
    }

    private static void formatLiteral(StringBuilder sb, LiteralAst lit) {
        switch (lit) {
            case LiteralAst.BoolLit b -> sb.append(b.value() ? "true" : "false");
            case LiteralAst.IntLit i -> sb.append(i.raw());
            case LiteralAst.DecLit d -> sb.append(d.raw());
            case LiteralAst.StrLit s -> formatQuotedString(sb, s.value());
        }
    }

    public static void formatQuotedString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
