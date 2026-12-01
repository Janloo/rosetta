package dev.rosetta.compiler.backend.wasm;

import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.hir.HirLowerer;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;
import dev.rosetta.compiler.hir.HirType.VariantSpec;
import dev.rosetta.compiler.lir.LirModule;
import dev.rosetta.compiler.mir.MirModule.EvidenceCallSpec;
import dev.rosetta.compiler.mir.MirModule.MirArtifact;
import dev.rosetta.compiler.mir.MirModule.MirNode;
import dev.rosetta.runtime.core.StrictJsonCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serializes target-agnostic {@link LirModule} schemas and lowered SSA Dataflow DAGs into
 * canonical JSON descriptors embedded in Target #2 ({@code wasm:wit} / {@code js:esm}).
 */
public final class WasmIrSerializer {

    private WasmIrSerializer() {
    }

    public static String serializeSchemasJson(LirModule lir) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, HirType> entry : lir.hir().schemas().entrySet()) {
            out.put(entry.getKey(), serializeHirType(entry.getValue()));
        }
        return StrictJsonCodec.writeString(out);
    }

    public static String serializeArtifactsJson(LirModule lir) {
        List<Map<String, Object>> list = new ArrayList<>(lir.artifacts().size());
        for (int i = 0; i < lir.artifacts().size(); i++) {
            MirArtifact art = lir.artifacts().get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", i);
            m.put("name", art.ast().qualifiedName());
            m.put("hash", art.artifactHash());
            m.put("capabilities", art.ast().capabilities());
            if (art.ast().trigger() instanceof TriggerAst.HttpTrigger http) {
                m.put("trigger", Map.of("kind", "http", "method", http.method(), "path", http.pathPattern()));
            } else if (art.ast().trigger() instanceof TriggerAst.CallTrigger call) {
                List<String> pNames = call.params().stream().map(ParamDeclAst::name).toList();
                m.put("trigger", Map.of("kind", "call", "params", pNames));
            }
            List<Map<String, Object>> nodes = new ArrayList<>(art.nodes().size());
            for (MirNode n : art.nodes()) {
                nodes.add(serializeMirNode(n));
            }
            m.put("nodes", nodes);
            m.put("emit", serializeExpr(art.emitExpr(), lir));
            list.add(m);
        }
        return StrictJsonCodec.writeString(list);
    }

    private static Map<String, Object> serializeMirNode(MirNode node) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", node.id());
        m.put("linearTx", node.valueType().equals(HirType.SpecialType.TX));
        NodeDeclAst ast = node.astNode();
        if (ast.rhs() instanceof NodeRhsAst.GuardRhs g) {
            m.put("kind", "guard");
            m.put("cond", serializeExpr(g.condition(), null));
            m.put("elseErr", g.elseError());
        } else if (node.evidenceCall() != null) {
            EvidenceCallSpec ev = node.evidenceCall();
            m.put("kind", "port");
            m.put("port", ev.portName());
            m.put("op", ev.opName());
            m.put("builtin", ev.builtinPort());
            if (ev.foreignCoordinate() != null) {
                m.put("coord", ev.foreignCoordinate());
            }
            if (ev.typeArg() != null) {
                m.put("typeArg", serializeHirType(ev.typeArg()));
            }
            List<Map<String, Object>> args = new ArrayList<>(ev.args().size());
            for (ExprAst a : ev.args()) {
                args.add(serializeExpr(a, null));
            }
            m.put("args", args);
            m.put("earlyExit", ev.earlyExitArms());
            Map<String, List<String>> variantFields = new LinkedHashMap<>();
            for (Map.Entry<String, VariantSpec> ve : ev.errorVariants().entrySet()) {
                variantFields.put(ve.getKey(), ve.getValue().fields().stream().map(FieldSpec::name).toList());
            }
            m.put("errDefs", variantFields);
        } else {
            ExprAst e = ((NodeRhsAst.ExprRhs) ast.rhs()).expr();
            m.put("kind", "pure");
            m.put("expr", serializeExpr(e, null));
        }

        List<Map<String, Object>> arms = new ArrayList<>(ast.errorArms().size());
        for (ErrorArmAst arm : ast.errorArms()) {
            arms.add(serializeArm(arm.pattern(), arm.handler()));
        }
        m.put("arms", arms);
        return m;
    }

    private static Map<String, Object> serializeArm(PatternAst pat, ExprAst handler) {
        Map<String, Object> m = new LinkedHashMap<>();
        switch (pat) {
            case PatternAst.WildcardPat ignored -> m.put("pat", Map.of("k", "_"));
            case PatternAst.LiteralPat lp -> m.put("pat", Map.of("k", "lit", "v", HirLowerer.evalLiteral(lp.literal())));
            case PatternAst.VariantPat vp -> m.put("pat", Map.of("k", "var", "name", vp.name(), "bind", vp.bindings()));
        }
        m.put("body", serializeExpr(handler, null));
        return m;
    }

    private static Map<String, Object> serializeExpr(ExprAst expr, LirModule optionalLir) {
        Map<String, Object> m = new LinkedHashMap<>();
        switch (expr) {
            case ExprAst.LiteralExpr lit -> {
                m.put("k", "lit");
                switch (lit.literal()) {
                    case LiteralAst.BoolLit b -> m.put("v", b.value());
                    case LiteralAst.IntLit i -> m.put("v", i.value());
                    case LiteralAst.DecLit d -> {
                        m.put("dec", true);
                        m.put("v", d.value());
                    }
                    case LiteralAst.StrLit s -> m.put("v", s.value());
                }
            }
            case ExprAst.IdentExpr id -> {
                m.put("k", "id");
                m.put("n", id.name());
            }
            case ExprAst.ParenExpr p -> {
                return serializeExpr(p.inner(), optionalLir);
            }
            case ExprAst.UnaryExpr un -> {
                m.put("k", "un");
                m.put("op", un.op());
                m.put("x", serializeExpr(un.operand(), optionalLir));
            }
            case ExprAst.BinaryExpr bin -> {
                m.put("k", "bin");
                m.put("op", bin.op());
                m.put("l", serializeExpr(bin.left(), optionalLir));
                m.put("r", serializeExpr(bin.right(), optionalLir));
            }
            case ExprAst.FieldAccessExpr fa -> {
                m.put("k", "get");
                m.put("t", serializeExpr(fa.target(), optionalLir));
                m.put("f", fa.field());
            }
            case ExprAst.RecordExpr rec -> {
                m.put("k", "rec");
                if (rec.spread() != null) {
                    m.put("spread", serializeExpr(rec.spread(), optionalLir));
                }
                List<Map<String, Object>> fs = new ArrayList<>(rec.fields().size());
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    fs.add(Map.of("n", fa.name(), "v", serializeExpr(fa.value(), optionalLir)));
                }
                m.put("fs", fs);
            }
            case ExprAst.ListExpr lst -> {
                m.put("k", "list");
                m.put("xs", lst.elements().stream().map(e -> serializeExpr(e, optionalLir)).toList());
            }
            case ExprAst.IfExpr iff -> {
                m.put("k", "if");
                m.put("c", serializeExpr(iff.cond(), optionalLir));
                m.put("t", serializeExpr(iff.thenExpr(), optionalLir));
                m.put("e", serializeExpr(iff.elseExpr(), optionalLir));
            }
            case ExprAst.MatchExpr me -> {
                m.put("k", "match");
                m.put("s", serializeExpr(me.scrutinee(), optionalLir));
                m.put("arms", me.arms().stream().map(a -> serializeArm(a.pattern(), a.body())).toList());
            }
            case ExprAst.CallExpr call -> {
                m.put("k", "call");
                m.put("fn", serializeExpr(call.callee(), optionalLir));
                if (!call.typeArgs().isEmpty()) {
                    m.put("targs", call.typeArgs().stream().map(WasmIrSerializer::serializeAstTypeSpec).toList());
                }
                m.put("args", call.args().stream().map(a -> serializeExpr(a, optionalLir)).toList());
            }
            case ExprAst.LambdaExpr lam -> {
                m.put("k", "lam");
                m.put("ps", lam.params().stream().map(ParamDeclAst::name).toList());
                m.put("b", serializeExpr(lam.body(), optionalLir));
            }
        }
        return m;
    }

    private static Map<String, Object> serializeAstTypeSpec(TypeSpecAst spec) {
        return switch (spec) {
            case TypeSpecAst.PrimType p -> serializeHirType(HirLowerer.lowerPrimTypePublic(p, "wasm"));
            case TypeSpecAst.RefType r -> Map.of("kind", "REF", "name", r.name());
            case TypeSpecAst.ContainerType c -> Map.of("kind", c.kind().toUpperCase(),
                    "elem", serializeAstTypeSpec(c.args().get(0)));
            default -> Map.of("kind", "ANY");
        };
    }

    public static Map<String, Object> serializeHirType(HirType type) {
        Map<String, Object> m = new LinkedHashMap<>();
        switch (type) {
            case HirType.PrimType p -> {
                m.put("kind", p.kind().name());
                RefinementSpec r = p.refinement();
                if (!r.isEmpty()) {
                    Map<String, Object> rm = new LinkedHashMap<>();
                    if (r.minLen() != null) rm.put("minLen", r.minLen());
                    if (r.maxLen() != null) rm.put("maxLen", r.maxLen());
                    if (r.regex() != null) rm.put("regex", r.regex());
                    if (r.minInt() != null) rm.put("minInt", r.minInt());
                    if (r.maxInt() != null) rm.put("maxInt", r.maxInt());
                    if (r.minDec() != null) rm.put("minDec", r.minDec().toPlainString());
                    if (r.exclusiveMinDec() != null) rm.put("exMinDec", r.exclusiveMinDec().toPlainString());
                    if (r.maxDec() != null) rm.put("maxDec", r.maxDec().toPlainString());
                    if (r.exclusiveMaxDec() != null) rm.put("exMaxDec", r.exclusiveMaxDec().toPlainString());
                    m.put("ref", rm);
                }
            }
            case HirType.OptType opt -> {
                m.put("kind", "OPT");
                m.put("elem", serializeHirType(opt.element()));
            }
            case HirType.ListType lst -> {
                m.put("kind", "LIST");
                m.put("elem", serializeHirType(lst.element()));
            }
            case HirType.EnumType en -> {
                m.put("kind", "ENUM");
                m.put("name", en.name());
                m.put("variants", en.variants());
            }
            case HirType.RecordType rec -> {
                m.put("kind", "RECORD");
                m.put("name", rec.name());
                if (rec.tableName() != null) {
                    m.put("table", rec.tableName());
                }
                List<Map<String, Object>> fs = new ArrayList<>(rec.fields().size());
                for (FieldSpec f : rec.fields()) {
                    Map<String, Object> fm = new LinkedHashMap<>();
                    fm.put("name", f.name());
                    fm.put("type", serializeHirType(f.type()));
                    fm.put("required", f.isRequired());
                    if (f.defaultValue() != null) fm.put("default", f.defaultValue());
                    if (f.sensitivity() != null && f.sensitivity() != dev.rosetta.runtime.core.Sensitivity.NONE) {
                        fm.put("sens", f.sensitivity().name());
                    }
                    if (f.primaryKey()) fm.put("pk", true);
                    if (f.uniqueConstraint() != null) fm.put("unique", f.uniqueConstraint());
                    fs.add(fm);
                }
                m.put("fields", fs);
            }
            default -> m.put("kind", "ANY");
        }
        return m;
    }
}
