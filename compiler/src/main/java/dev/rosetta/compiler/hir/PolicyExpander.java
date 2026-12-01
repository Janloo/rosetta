package dev.rosetta.compiler.hir;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hir.HirModule.PolicySpec;
import dev.rosetta.compiler.hir.HirModule.PortOpSpec;
import dev.rosetta.compiler.hir.HirModule.PortSpec;
import dev.rosetta.compiler.hir.HirType.VariantSpec;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic Rosetta v0.2 {@code policy} domain-projection expander ({@code \Pi_{\Delta(n)}}):
 * projects reusable typed error-mapping clauses onto each fallible SSA node's closed error universe,
 * preserving {@code Artifact#nodeId} causal provenance and 100% Maranget totality without wildcards.
 */
public final class PolicyExpander {

    private PolicyExpander() {
    }

    public static ArtifactDeclAst expandArtifact(
            ArtifactDeclAst art,
            Map<String, PortSpec> ports,
            Map<String, PolicySpec> policies
    ) {
        if (art.usedPolicies().isEmpty() && art.nodes().stream().allMatch(n -> n.policyRefs().isEmpty())) {
            return art;
        }

        // Validate artifact-level policy references upfront
        for (PolicyRefAst uref : art.usedPolicies()) {
            validatePolicyRefArity(art.qualifiedName(), uref, policies);
        }

        Set<String> localBindings = new HashSet<>();
        if (art.trigger() instanceof TriggerAst.CallTrigger call) {
            for (ParamDeclAst p : call.params()) {
                localBindings.add(p.name());
            }
        }
        for (NodeDeclAst n : art.nodes()) {
            localBindings.add(n.id());
        }

        Set<Integer> contributedArtifactPolicies = new HashSet<>();
        List<NodeDeclAst> expandedNodes = new ArrayList<>(art.nodes().size());

        for (NodeDeclAst node : art.nodes()) {
            for (PolicyRefAst nref : node.policyRefs()) {
                validatePolicyRefArity(art.qualifiedName() + "#" + node.id(), nref, policies);
            }

            Set<String> errorUniverse = resolveNodeErrorUniverse(node, ports, localBindings);
            if (errorUniverse == null) {
                // Unknown port or arity error on call: leave unexpanded so StaticChecker emits exact diagnostic
                expandedNodes.add(node);
                continue;
            }
            if (errorUniverse.isEmpty()) {
                if (!node.policyRefs().isEmpty()) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(
                                    art.qualifiedName() + "#" + node.id(),
                                    "fallible_node",
                                    "@" + node.policyRefs().get(0).policyName(),
                                    "Pure node cannot apply error policy",
                                    node.id()
                            )
                    );
                }
                expandedNodes.add(node);
                continue;
            }

            List<ErrorArmAst> combinedArms = new ArrayList<>(node.errorArms());
            Set<String> covered = new LinkedHashSet<>();
            for (ErrorArmAst explicit : node.errorArms()) {
                if (explicit.pattern() instanceof PatternAst.VariantPat vp) {
                    covered.add(vp.name());
                }
            }

            // Step B: Node-level | @Policy(...) projection (must be locally non-vacuous)
            for (PolicyRefAst nref : node.policyRefs()) {
                PolicySpec pspec = policies.get(nref.policyName());
                List<ErrorArmAst> projected = projectArms(pspec, nref.args(), errorUniverse, covered, node);
                if (projected.isEmpty()) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(
                                    art.qualifiedName() + "#" + node.id(),
                                    "applicable_policy",
                                    "@" + nref.policyName(),
                                    "Redundant or inapplicable node policy",
                                    node.id()
                            )
                    );
                }
                combinedArms.addAll(projected);
            }

            // Step C: Artifact-level `use policy ...` projection
            for (int j = 0; j < art.usedPolicies().size(); j++) {
                PolicyRefAst uref = art.usedPolicies().get(j);
                PolicySpec pspec = policies.get(uref.policyName());
                List<ErrorArmAst> projected = projectArms(pspec, uref.args(), errorUniverse, covered, node);
                if (!projected.isEmpty()) {
                    contributedArtifactPolicies.add(j);
                    combinedArms.addAll(projected);
                }
            }

            expandedNodes.add(new NodeDeclAst(
                    node.id(),
                    node.rhs(),
                    combinedArms,
                    List.of(),
                    node.span()
            ));
        }

        // Artifact-level non-vacuity check: every declared `use policy` must contribute >= 1 arm
        for (int j = 0; j < art.usedPolicies().size(); j++) {
            if (!contributedArtifactPolicies.contains(j)) {
                PolicyRefAst unused = art.usedPolicies().get(j);
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(
                                art.qualifiedName(),
                                "applicable_use_policy",
                                unused.policyName(),
                                "Vacuous artifact policy covers no node errors",
                                art.qualifiedName()
                        )
                );
            }
        }

        return new ArtifactDeclAst(
                art.annotations(),
                art.qualifiedName(),
                art.capabilities(),
                art.returnType(),
                art.trigger(),
                List.of(),
                art.oracles(),
                expandedNodes,
                art.emitExpr(),
                art.span()
        );
    }

    private static void validatePolicyRefArity(
            String origin,
            PolicyRefAst ref,
            Map<String, PolicySpec> policies
    ) {
        PolicySpec spec = policies.get(ref.policyName());
        if (spec == null) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(origin, "declared_policy", ref.policyName(), "Unknown error policy", origin)
            );
        }
        if (spec.params().size() != ref.args().size()) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(
                            origin,
                            "policy_arity_" + spec.params().size(),
                            "policy_arity_" + ref.args().size(),
                            "Policy argument arity mismatch",
                            origin
                    )
            );
        }
    }

    /**
     * Returns empty set for pure expressions, non-empty set for valid fallible nodes,
     * or {@code null} when a port call has an unresolved overload (deferred to StaticChecker).
     */
    private static Set<String> resolveNodeErrorUniverse(
            NodeDeclAst node,
            Map<String, PortSpec> ports,
            Set<String> localBindings
    ) {
        if (node.rhs() instanceof NodeRhsAst.GuardRhs g) {
            return Set.of(g.elseError());
        }
        ExprAst expr = ((NodeRhsAst.ExprRhs) node.rhs()).expr();
        if (expr instanceof ExprAst.CallExpr call
                && call.callee() instanceof ExprAst.FieldAccessExpr fa
                && fa.target() instanceof ExprAst.IdentExpr targetId
                && !localBindings.contains(targetId.name())) {
            PortSpec pspec = ports.get(targetId.name());
            if (pspec == null) {
                return Set.of();
            }
            PortOpSpec matched = null;
            for (PortOpSpec cand : pspec.overloads(fa.field())) {
                if (cand.params().size() == call.args().size()) {
                    matched = cand;
                    break;
                }
            }
            if (matched == null) {
                return null;
            }
            Set<String> universe = new LinkedHashSet<>();
            for (VariantSpec v : matched.requiredErrors()) {
                universe.add(v.name());
            }
            for (VariantSpec v : matched.optionalErrors()) {
                universe.add(v.name());
            }
            return universe;
        }
        return Set.of();
    }

    private static List<ErrorArmAst> projectArms(
            PolicySpec pspec,
            List<ExprAst> args,
            Set<String> errorUniverse,
            Set<String> covered,
            NodeDeclAst targetNode
    ) {
        Map<String, ExprAst> subst = new LinkedHashMap<>();
        for (int i = 0; i < pspec.params().size(); i++) {
            subst.put(pspec.params().get(i).name(), args.get(i));
        }

        List<ErrorArmAst> out = new ArrayList<>();
        for (ErrorArmAst arm : pspec.arms()) {
            if (arm.pattern() instanceof PatternAst.VariantPat vp) {
                if (errorUniverse.contains(vp.name()) && !covered.contains(vp.name())) {
                    Set<String> armShadow = HirLowerer.extractPatternBindings(vp);
                    ExprAst specializedHandler = subst.isEmpty()
                            ? arm.handler()
                            : substituteExpr(arm.handler(), subst, armShadow);
                    out.add(new ErrorArmAst(vp, specializedHandler, targetNode.span()));
                    covered.add(vp.name());
                }
            }
        }
        return out;
    }

    public static ExprAst substituteExpr(
            ExprAst expr,
            Map<String, ExprAst> subst,
            Set<String> shadowed
    ) {
        return switch (expr) {
            case ExprAst.LiteralExpr lit -> lit;
            case ExprAst.IdentExpr id -> (!shadowed.contains(id.name()) && subst.containsKey(id.name()))
                    ? subst.get(id.name())
                    : id;
            case ExprAst.ParenExpr p -> new ExprAst.ParenExpr(substituteExpr(p.inner(), subst, shadowed));
            case ExprAst.RecordExpr rec -> {
                ExprAst nextSpread = rec.spread() == null ? null : substituteExpr(rec.spread(), subst, shadowed);
                List<ExprAst.FieldAssignAst> nextFields = new ArrayList<>(rec.fields().size());
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    nextFields.add(new ExprAst.FieldAssignAst(fa.name(), substituteExpr(fa.value(), subst, shadowed)));
                }
                yield new ExprAst.RecordExpr(nextSpread, nextFields);
            }
            case ExprAst.ListExpr lst -> {
                List<ExprAst> elems = new ArrayList<>(lst.elements().size());
                for (ExprAst el : lst.elements()) {
                    elems.add(substituteExpr(el, subst, shadowed));
                }
                yield new ExprAst.ListExpr(elems);
            }
            case ExprAst.IfExpr iff -> new ExprAst.IfExpr(
                    substituteExpr(iff.cond(), subst, shadowed),
                    substituteExpr(iff.thenExpr(), subst, shadowed),
                    substituteExpr(iff.elseExpr(), subst, shadowed)
            );
            case ExprAst.MatchExpr m -> {
                ExprAst nextScrut = substituteExpr(m.scrutinee(), subst, shadowed);
                List<ExprAst.MatchArmAst> nextArms = new ArrayList<>(m.arms().size());
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    Set<String> nextShadow = new HashSet<>(shadowed);
                    nextShadow.addAll(HirLowerer.extractPatternBindings(arm.pattern()));
                    nextArms.add(new ExprAst.MatchArmAst(arm.pattern(), substituteExpr(arm.body(), subst, nextShadow)));
                }
                yield new ExprAst.MatchExpr(nextScrut, nextArms);
            }
            case ExprAst.LambdaExpr lam -> {
                Set<String> nextShadow = new HashSet<>(shadowed);
                for (ParamDeclAst p : lam.params()) {
                    nextShadow.add(p.name());
                }
                yield new ExprAst.LambdaExpr(lam.params(), substituteExpr(lam.body(), subst, nextShadow));
            }
            case ExprAst.UnaryExpr un -> new ExprAst.UnaryExpr(un.op(), substituteExpr(un.operand(), subst, shadowed));
            case ExprAst.BinaryExpr bin -> new ExprAst.BinaryExpr(
                    bin.op(),
                    substituteExpr(bin.left(), subst, shadowed),
                    substituteExpr(bin.right(), subst, shadowed)
            );
            case ExprAst.FieldAccessExpr fa -> new ExprAst.FieldAccessExpr(
                    substituteExpr(fa.target(), subst, shadowed),
                    fa.field()
            );
            case ExprAst.CallExpr call -> {
                ExprAst nextCallee = substituteExpr(call.callee(), subst, shadowed);
                List<ExprAst> nextArgs = new ArrayList<>(call.args().size());
                for (ExprAst arg : call.args()) {
                    nextArgs.add(substituteExpr(arg, subst, shadowed));
                }
                yield new ExprAst.CallExpr(nextCallee, call.typeArgs(), nextArgs);
            }
        };
    }
}
