package dev.rosetta.compiler.lir;

import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.hir.HirModule;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.mir.MirModule;
import dev.rosetta.compiler.mir.MirModule.MirArtifact;
import dev.rosetta.compiler.mir.MirModule.MirNode;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.diag.DagIndex;
import dev.rosetta.runtime.diag.DagIndex.ArtifactDagInfo;
import dev.rosetta.runtime.diag.DagIndex.NodeDagInfo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Target-agnostic Low-Level IR (LIR) module carrying lowered artifacts, topologies,
 * static {@link DagIndex} metadata ({@code META-INF/rosetta/dag-index.json}) with field-level
 * GDPR taint propagation ({@code $self}), and portable SQL DDL.
 */
public record LirModule(
        String moduleName,
        HirModule hir,
        List<MirArtifact> artifacts,
        List<TopologyDeclAst> topologies,
        DagIndex dagIndex,
        String ddlSql
) {

    public static LirModule lower(MirModule mir) {
        HirModule hir = mir.hir();
        DagIndex dagIndex = buildDagIndex(hir, mir.artifacts());
        String ddlSql = SqlDdlSynthesizer.synthesize(hir.schemas());
        return new LirModule(
                hir.name(),
                hir,
                mir.artifacts(),
                hir.topologies(),
                dagIndex,
                ddlSql
        );
    }

    private static DagIndex buildDagIndex(HirModule hir, List<MirArtifact> artifacts) {
        Map<String, Sensitivity> moduleSensitivities = collectModuleFieldSensitivities(hir);
        Map<String, ArtifactDagInfo> artMap = new LinkedHashMap<>();

        for (MirArtifact art : artifacts) {
            List<NodeDagInfo> nodeInfos = new ArrayList<>(art.nodes().size());
            Map<String, Sensitivity> nodeSummarySens = new LinkedHashMap<>();

            for (MirNode n : art.nodes()) {
                Map<String, Sensitivity> nodeSens = computeNodeSensitivities(
                        n, art.nodeTypes(), moduleSensitivities, nodeSummarySens);
                Sensitivity summary = computeTypeOrSelfMaxSensitivity(n.valueType(), moduleSensitivities, nodeSens);
                nodeSummarySens.put(n.id(), summary);

                nodeInfos.add(new NodeDagInfo(
                        n.id(),
                        n.topoIndex(),
                        n.incomingEdges(),
                        nodeSens
                ));
            }
            artMap.put(art.ast().qualifiedName(), new ArtifactDagInfo(
                    art.ast().qualifiedName(),
                    art.artifactHash(),
                    nodeInfos,
                    moduleSensitivities
            ));
        }
        return new DagIndex("0.1", artMap);
    }

    private static Map<String, Sensitivity> computeNodeSensitivities(
            MirNode node,
            Map<String, HirType> nodeTypes,
            Map<String, Sensitivity> moduleSens,
            Map<String, Sensitivity> upstreamScalarSens
    ) {
        if (node.valueType() instanceof HirType.RecordType rec) {
            Map<String, Sensitivity> m = new LinkedHashMap<>();
            for (FieldSpec fs : rec.fields()) {
                Sensitivity s = fs.sensitivity() != Sensitivity.NONE
                        ? fs.sensitivity()
                        : moduleSens.getOrDefault(fs.name(), Sensitivity.NONE);
                if (s != Sensitivity.NONE) {
                    m.put(fs.name(), s);
                }
            }
            if (node.astNode().rhs() instanceof NodeRhsAst.ExprRhs(ExprAst.RecordExpr recExpr)) {
                for (ExprAst.FieldAssignAst fa : recExpr.fields()) {
                    Sensitivity rhsTaint = evalExprTaint(fa.value(), nodeTypes, moduleSens, upstreamScalarSens);
                    if (rhsTaint != Sensitivity.NONE) {
                        m.merge(fa.name(), rhsTaint, LirModule::maxSens);
                    }
                }
            }
            return m;
        }
        if (node.valueType() instanceof HirType.PageType) {
            return Map.of();
        }

        // Scalar / non-record node: propagate taint if RHS consumes sensitive fields or produces Auth secrets
        if (node.evidenceCall() != null
                && "Auth".equals(node.evidenceCall().portName())
                && ("issueToken".equals(node.evidenceCall().opName())
                || "hashPassword".equals(node.evidenceCall().opName()))) {
            return Map.of("$self", Sensitivity.SECRET);
        }
        NodeDeclAst astNode = node.astNode();
        if (astNode.rhs() instanceof NodeRhsAst.ExprRhs(ExprAst expr)) {
            Sensitivity taint = evalExprTaint(expr, nodeTypes, moduleSens, upstreamScalarSens);
            if (taint != Sensitivity.NONE) {
                return Map.of("$self", taint);
            }
        }
        return Map.of();
    }

    private static Sensitivity evalExprTaint(
            ExprAst expr,
            Map<String, HirType> nodeTypes,
            Map<String, Sensitivity> moduleSens,
            Map<String, Sensitivity> upstreamScalarSens
    ) {
        return switch (expr) {
            case ExprAst.LiteralExpr ignored -> Sensitivity.NONE;
            case ExprAst.IdentExpr id -> {
                HirType t = nodeTypes.get(id.name());
                if (t instanceof HirType.RecordType rec) {
                    yield maxRecordSensitivity(rec, moduleSens);
                }
                yield upstreamScalarSens.getOrDefault(id.name(), Sensitivity.NONE);
            }
            case ExprAst.FieldAccessExpr fa -> {
                if (fa.target() instanceof ExprAst.IdentExpr recId
                        && nodeTypes.get(recId.name()) instanceof HirType.RecordType rec) {
                    FieldSpec fs = rec.field(fa.field());
                    if (fs != null && fs.sensitivity() != Sensitivity.NONE) {
                        yield fs.sensitivity();
                    }
                    yield moduleSens.getOrDefault(fa.field(), Sensitivity.NONE);
                }
                yield moduleSens.getOrDefault(fa.field(),
                        evalExprTaint(fa.target(), nodeTypes, moduleSens, upstreamScalarSens));
            }
            case ExprAst.ParenExpr p -> evalExprTaint(p.inner(), nodeTypes, moduleSens, upstreamScalarSens);
            case ExprAst.UnaryExpr u -> evalExprTaint(u.operand(), nodeTypes, moduleSens, upstreamScalarSens);
            case ExprAst.BinaryExpr b -> maxSens(
                    evalExprTaint(b.left(), nodeTypes, moduleSens, upstreamScalarSens),
                    evalExprTaint(b.right(), nodeTypes, moduleSens, upstreamScalarSens)
            );
            case ExprAst.IfExpr iff -> maxSens(
                    evalExprTaint(iff.thenExpr(), nodeTypes, moduleSens, upstreamScalarSens),
                    evalExprTaint(iff.elseExpr(), nodeTypes, moduleSens, upstreamScalarSens)
            );
            case ExprAst.CallExpr call -> {
                Sensitivity acc = Sensitivity.NONE;
                for (ExprAst arg : call.args()) {
                    acc = maxSens(acc, evalExprTaint(arg, nodeTypes, moduleSens, upstreamScalarSens));
                }
                yield acc;
            }
            case ExprAst.RecordExpr rec -> {
                Sensitivity acc = rec.spread() == null
                        ? Sensitivity.NONE
                        : evalExprTaint(rec.spread(), nodeTypes, moduleSens, upstreamScalarSens);
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    acc = maxSens(acc, evalExprTaint(fa.value(), nodeTypes, moduleSens, upstreamScalarSens));
                }
                yield acc;
            }
            case ExprAst.ListExpr lst -> {
                Sensitivity acc = Sensitivity.NONE;
                for (ExprAst el : lst.elements()) {
                    acc = maxSens(acc, evalExprTaint(el, nodeTypes, moduleSens, upstreamScalarSens));
                }
                yield acc;
            }
            case ExprAst.MatchExpr m -> {
                Sensitivity acc = evalExprTaint(m.scrutinee(), nodeTypes, moduleSens, upstreamScalarSens);
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    acc = maxSens(acc, evalExprTaint(arm.body(), nodeTypes, moduleSens, upstreamScalarSens));
                }
                yield acc;
            }
            case ExprAst.LambdaExpr lam -> evalExprTaint(lam.body(), nodeTypes, moduleSens, upstreamScalarSens);
        };
    }

    private static Sensitivity computeTypeOrSelfMaxSensitivity(
            HirType type,
            Map<String, Sensitivity> moduleSens,
            Map<String, Sensitivity> nodeSens
    ) {
        if (nodeSens.containsKey("$self")) {
            return nodeSens.get("$self");
        }
        if (type instanceof HirType.RecordType rec) {
            return maxRecordSensitivity(rec, moduleSens);
        }
        return Sensitivity.NONE;
    }

    private static Sensitivity maxRecordSensitivity(HirType.RecordType rec, Map<String, Sensitivity> moduleSens) {
        Sensitivity acc = Sensitivity.NONE;
        for (FieldSpec fs : rec.fields()) {
            Sensitivity s = fs.sensitivity() != Sensitivity.NONE
                    ? fs.sensitivity()
                    : moduleSens.getOrDefault(fs.name(), Sensitivity.NONE);
            acc = maxSens(acc, s);
        }
        return acc;
    }

    private static Sensitivity maxSens(Sensitivity a, Sensitivity b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static int rank(Sensitivity s) {
        if (s == null) return 0;
        return switch (s) {
            case NONE -> 0;
            case PSEUDO -> 1;
            case PII -> 2;
            case SENSITIVE -> 3;
            case SECRET -> 4;
        };
    }

    private static Map<String, Sensitivity> collectModuleFieldSensitivities(HirModule hir) {
        Map<String, Sensitivity> map = new LinkedHashMap<>();
        for (HirType t : hir.schemas().values()) {
            if (t instanceof HirType.RecordType rec) {
                for (FieldSpec fs : rec.fields()) {
                    if (fs.sensitivity() != Sensitivity.NONE) {
                        map.put(fs.name(), fs.sensitivity());
                        String snake = SqlDdlSynthesizer.camelToSnake(fs.name());
                        map.put(snake, fs.sensitivity());
                        map.put(fs.name().toLowerCase(Locale.ROOT), fs.sensitivity());
                    }
                }
            }
        }
        return map;
    }
}
