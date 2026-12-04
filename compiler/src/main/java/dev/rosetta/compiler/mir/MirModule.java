package dev.rosetta.compiler.mir;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.check.StaticChecker.CheckResult;
import dev.rosetta.compiler.check.StaticChecker.CheckedArtifactInfo;
import dev.rosetta.compiler.hir.HirLowerer;
import dev.rosetta.compiler.hir.HirModule;
import dev.rosetta.compiler.hir.HirModule.PortOpSpec;
import dev.rosetta.compiler.hir.HirModule.PortSpec;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.VariantSpec;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mid-Level IR (MIR) Typed SSA/ANF DAG with {@code DeadNodeElimPass} and
 * {@code EvidencePassingPass}.
 */
public record MirModule(
        HirModule hir,
        List<MirArtifact> artifacts) {

    public record EvidenceCallSpec(
            String portName,
            String opName,
            boolean builtinPort,
            String foreignCoordinate,
            HirType typeArg,
            List<ExprAst> args,
            Map<String, VariantSpec> errorVariants,
            boolean earlyExitArms) {
    }

    public record MirNode(
            String id,
            int topoIndex,
            boolean effectful,
            NodeDeclAst astNode,
            HirType valueType,
            EvidenceCallSpec evidenceCall,
            List<String> incomingEdges) {
    }

    public record MirArtifact(
            ArtifactDeclAst ast,
            String artifactHash,
            HirType returnType,
            List<MirNode> nodes,
            ExprAst emitExpr,
            Map<String, HirType> nodeTypes,
            Set<String> linearTxNodes) {
    }

    public static MirModule lower(CheckResult checked) {
        HirModule hir = checked.hir();
        List<MirArtifact> mirArts = new ArrayList<>(hir.artifacts().size());

        for (ArtifactDeclAst art : hir.artifacts()) {
            CheckedArtifactInfo info = checked.checkedArtifacts().get(art.qualifiedName());
            MirArtifact rawMir = buildArtifactMir(hir, art, info);
            MirArtifact pruned = runDeadNodeElimPass(rawMir);
            mirArts.add(pruned);
        }
        return new MirModule(hir, List.copyOf(mirArts));
    }

    private static MirArtifact buildArtifactMir(
            HirModule hir,
            ArtifactDeclAst art,
            CheckedArtifactInfo info) {
        Set<String> allNodeIds = new LinkedHashSet<>();
        for (NodeDeclAst n : art.nodes()) {
            allNodeIds.add(n.id());
        }

        List<MirNode> nodes = new ArrayList<>(art.nodes().size());
        int idx = 0;
        for (NodeDeclAst n : art.nodes()) {
            Set<String> deps = new LinkedHashSet<>();
            HirLowerer.collectNodeRefs(n, allNodeIds, deps);

            EvidenceCallSpec evCall = resolveEvidencePassing(hir, art, n, info);
            boolean nestedPortCall = (n.rhs() instanceof NodeRhsAst.ExprRhs er)
                    && containsPortCall(er.expr(), hir.ports());
            boolean effectful = (n.rhs() instanceof NodeRhsAst.GuardRhs)
                    || evCall != null
                    || nestedPortCall
                    || info.linearTxNodes().contains(n.id());
            HirType valType = info.nodeTypes().getOrDefault(n.id(), HirType.ANY);

            nodes.add(new MirNode(
                    n.id(),
                    idx++,
                    effectful,
                    n,
                    valType,
                    evCall,
                    List.copyOf(deps)));
        }

        String artHash = hir.digest().artifactHash(art.qualifiedName());
        return new MirArtifact(
                art,
                artHash,
                info.returnType(),
                List.copyOf(nodes),
                art.emitExpr(),
                info.nodeTypes(),
                info.linearTxNodes());
    }

    /**
     * Dead-Node Elimination Pass: retains all nodes reachable from {@code emitExpr}
     * and all effectful/guard/linear nodes along with their upstream transitive
     * closure.
     */
    public static MirArtifact runDeadNodeElimPass(MirArtifact artifact) {
        Map<String, MirNode> byId = new LinkedHashMap<>();
        for (MirNode n : artifact.nodes()) {
            byId.put(n.id(), n);
        }

        Set<String> live = new HashSet<>();
        Deque<String> worklist = new ArrayDeque<>();

        Set<String> emitRefs = new LinkedHashSet<>();
        HirLowerer.collectExprRefs(artifact.emitExpr(), byId.keySet(), Set.of(), emitRefs);
        for (String r : emitRefs) {
            if (live.add(r)) {
                worklist.add(r);
            }
        }
        for (MirNode n : artifact.nodes()) {
            if (n.effectful() && live.add(n.id())) {
                worklist.add(n.id());
            }
        }

        while (!worklist.isEmpty()) {
            String cur = worklist.removeFirst();
            MirNode node = byId.get(cur);
            if (node != null) {
                for (String dep : node.incomingEdges()) {
                    if (live.add(dep)) {
                        worklist.add(dep);
                    }
                }
            }
        }

        List<MirNode> kept = new ArrayList<>(live.size());
        int newTopo = 0;
        for (MirNode n : artifact.nodes()) {
            if (live.contains(n.id())) {
                kept.add(new MirNode(
                        n.id(),
                        newTopo++,
                        n.effectful(),
                        n.astNode(),
                        n.valueType(),
                        n.evidenceCall(),
                        n.incomingEdges()));
            }
        }

        return new MirArtifact(
                artifact.ast(),
                artifact.artifactHash(),
                artifact.returnType(),
                List.copyOf(kept),
                artifact.emitExpr(),
                artifact.nodeTypes(),
                artifact.linearTxNodes());
    }

    /**
     * Evidence-Passing Pass: lowers capability {@code Port.op(...)} calls into
     * direct
     * {@link EvidenceCallSpec} entries targeting {@code EvidenceVector} slots
     * without continuation capture.
     */
    private static boolean containsPortCall(ExprAst expr, Map<String, PortSpec> ports) {
        if (expr == null) {
            return false;
        }
        return switch (expr) {
            case ExprAst.CallExpr call -> {
                if (call.callee() instanceof ExprAst.FieldAccessExpr fa
                        && fa.target() instanceof ExprAst.IdentExpr id
                        && ports.containsKey(id.name())) {
                    yield true;
                }
                if (containsPortCall(call.callee(), ports)) {
                    yield true;
                }
                for (ExprAst arg : call.args()) {
                    if (containsPortCall(arg, ports)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ExprAst.IfExpr iff -> containsPortCall(iff.cond(), ports)
                    || containsPortCall(iff.thenExpr(), ports)
                    || containsPortCall(iff.elseExpr(), ports);
            case ExprAst.MatchExpr m -> {
                if (containsPortCall(m.scrutinee(), ports)) {
                    yield true;
                }
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    if (containsPortCall(arm.body(), ports)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ExprAst.ParenExpr p -> containsPortCall(p.inner(), ports);
            case ExprAst.UnaryExpr u -> containsPortCall(u.operand(), ports);
            case ExprAst.BinaryExpr b -> containsPortCall(b.left(), ports) || containsPortCall(b.right(), ports);
            case ExprAst.FieldAccessExpr fa -> containsPortCall(fa.target(), ports);
            case ExprAst.RecordExpr rec -> {
                if (containsPortCall(rec.spread(), ports)) {
                    yield true;
                }
                for (ExprAst.FieldAssignAst f : rec.fields()) {
                    if (containsPortCall(f.value(), ports)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ExprAst.ListExpr lst -> {
                for (ExprAst e : lst.elements()) {
                    if (containsPortCall(e, ports)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ExprAst.LambdaExpr lam -> containsPortCall(lam.body(), ports);
            default -> false;
        };
    }

    private static EvidenceCallSpec resolveEvidencePassing(
            HirModule hir,
            ArtifactDeclAst art,
            NodeDeclAst node,
            CheckedArtifactInfo info) {
        if (!(node.rhs() instanceof NodeRhsAst.ExprRhs(ExprAst expr))) {
            return null;
        }
        if (!(expr instanceof ExprAst.CallExpr call)
                || !(call.callee() instanceof ExprAst.FieldAccessExpr fa)
                || !(fa.target() instanceof ExprAst.IdentExpr targetId)) {
            return null;
        }
        PortSpec portSpec = hir.ports().get(targetId.name());
        if (portSpec == null) {
            return null;
        }
        PortOpSpec opSpec = null;
        for (PortOpSpec cand : portSpec.overloads(fa.field())) {
            if (cand.params().size() == call.args().size()) {
                opSpec = cand;
                break;
            }
        }
        if (opSpec == null) {
            return null;
        }

        HirType resolvedTypeArg = null;
        if (!call.typeArgs().isEmpty()) {
            resolvedTypeArg = resolveTypeArg(hir, call.typeArgs().get(0));
        }

        Map<String, VariantSpec> errs = new LinkedHashMap<>();
        opSpec.requiredErrors().forEach(v -> errs.put(v.name(), v));
        opSpec.optionalErrors().forEach(v -> errs.put(v.name(), v));

        boolean earlyExit = info.nodeHasEarlyExitArms().getOrDefault(node.id(), true);
        return new EvidenceCallSpec(
                portSpec.name(),
                opSpec.name(),
                portSpec.builtin(),
                portSpec.foreignCoordinate(),
                resolvedTypeArg,
                call.args(),
                Collections.unmodifiableMap(errs),
                earlyExit);
    }

    private static HirType resolveTypeArg(HirModule hir, TypeSpecAst spec) {
        return switch (spec) {
            case TypeSpecAst.RefType ref -> hir.schemas().getOrDefault(ref.name(), HirType.ANY);
            case TypeSpecAst.PrimType p -> HirLowerer.lowerPrimTypePublic(p, hir.name());
            case TypeSpecAst.ContainerType c -> switch (c.kind()) {
                case "opt" -> new HirType.OptType(resolveTypeArg(hir, c.args().get(0)));
                case "list" -> new HirType.ListType(resolveTypeArg(hir, c.args().get(0)));
                case "page" -> new HirType.PageType(resolveTypeArg(hir, c.args().get(0)));
                case "map" ->
                    new HirType.MapType(resolveTypeArg(hir, c.args().get(0)), resolveTypeArg(hir, c.args().get(1)));
                default -> HirType.ANY;
            };
            default -> HirType.ANY;
        };
    }
}
