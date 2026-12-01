package dev.rosetta.compiler.check;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.OracleAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyStmtAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.ast.SourceSpan;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.check.MarangetExhaustivenessChecker.ExhaustivenessReport;
import dev.rosetta.compiler.check.RefinementValidator.ConstVal;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hir.HirLowerer;
import dev.rosetta.compiler.hir.HirModule;
import dev.rosetta.compiler.hir.HirModule.PolicySpec;
import dev.rosetta.compiler.hir.HirModule.PortOpSpec;
import dev.rosetta.compiler.hir.HirModule.PortSpec;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.VariantSpec;
import dev.rosetta.compiler.smt.DeterministicSmtSolver;
import dev.rosetta.compiler.smt.SmtObligation;
import dev.rosetta.compiler.smt.SmtVerificationEngine;
import dev.rosetta.runtime.core.Sensitivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bidirectional type, effect/capability, GDPR URL & error-payload privacy, Maranget exhaustiveness,
 * formal SMT verification ({@code stage: "SMT"}), and {@code @linear} resource checker.
 */
public final class StaticChecker {

    private static final Pattern ROUTE_PARAM_PATTERN = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Set<String> SUPPORTED_TARGETS = Set.of("jvm:21", "jvm:25", "wasm:wit", "js:esm");

    public record CheckedArtifactInfo(
            String artifactName,
            HirType returnType,
            Map<String, HirType> nodeTypes,
            Map<String, Boolean> nodeHasEarlyExitArms,
            Set<String> linearTxNodes
    ) {
    }

    public record CheckResult(
            HirModule hir,
            Map<String, CheckedArtifactInfo> checkedArtifacts,
            List<SmtObligation> smtObligations
    ) {
        public CheckResult {
            smtObligations = smtObligations == null ? List.of() : List.copyOf(smtObligations);
        }

        public CheckResult(HirModule hir, Map<String, CheckedArtifactInfo> checkedArtifacts) {
            this(hir, checkedArtifacts, List.of());
        }
    }

    private final HirModule hir;
    private final DeterministicSmtSolver smtSolver;
    private final Map<String, String> enumVariantToSchema = new LinkedHashMap<>();
    private final Map<String, Sensitivity> tableFieldSensitivities = new LinkedHashMap<>();
    private final Map<String, VariantSpec> globalPortErrorVariants = new LinkedHashMap<>();
    private final Map<String, ArtifactDeclAst> rawArtifactByName = new LinkedHashMap<>();

    private StaticChecker(HirModule hir, DeterministicSmtSolver smtSolver) {
        this.hir = hir;
        this.smtSolver = smtSolver;
        for (Map.Entry<String, HirType> e : hir.schemas().entrySet()) {
            if (e.getValue() instanceof HirType.EnumType en) {
                for (String v : en.variants()) {
                    enumVariantToSchema.putIfAbsent(v, en.name());
                }
            } else if (e.getValue() instanceof HirType.RecordType rec) {
                for (FieldSpec fs : rec.fields()) {
                    if (isForbiddenLeakSensitivity(fs.sensitivity())) {
                        tableFieldSensitivities.putIfAbsent(fs.name(), fs.sensitivity());
                    }
                }
            }
        }
        for (PortSpec ps : hir.ports().values()) {
            for (List<PortOpSpec> overloads : ps.operationsByName().values()) {
                for (PortOpSpec op : overloads) {
                    op.requiredErrors().forEach(v -> globalPortErrorVariants.putIfAbsent(v.name(), v));
                    op.optionalErrors().forEach(v -> globalPortErrorVariants.putIfAbsent(v.name(), v));
                }
            }
        }
        for (ArtifactDeclAst raw : hir.rawArtifacts()) {
            rawArtifactByName.put(raw.qualifiedName(), raw);
        }
    }

    public static CheckResult check(HirModule hir) {
        return check(hir, new DeterministicSmtSolver());
    }

    public static CheckResult check(HirModule hir, DeterministicSmtSolver smtSolver) {
        return new StaticChecker(hir, smtSolver).checkAll();
    }

    private CheckResult checkAll() {
        for (TopologyDeclAst topo : hir.topologies()) {
            for (TopologyStmtAst stmt : topo.statements()) {
                if (stmt instanceof TopologyStmtAst.TargetStmt t && !SUPPORTED_TARGETS.contains(t.target())) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(
                                    topo.name(),
                                    "supported_target",
                                    t.target(),
                                    "Unsupported compilation target",
                                    topo.name()
                            )
                    );
                }
            }
        }

        // Validate standalone policy definitions (type safety + GDPR sensitive leak prevention)
        for (PolicySpec pol : hir.policies().values()) {
            checkStandalonePolicy(pol);
        }

        Map<String, CheckedArtifactInfo> checked = new LinkedHashMap<>();
        Map<String, Map<String, HirType>> allNodeTypes = new LinkedHashMap<>();
        for (ArtifactDeclAst art : hir.artifacts()) {
            CheckedArtifactInfo info = checkArtifact(art);
            checked.put(art.qualifiedName(), info);
            allNodeTypes.put(art.qualifiedName(), info.nodeTypes());
        }

        SmtVerificationEngine smtEngine = new SmtVerificationEngine(hir, smtSolver);
        List<SmtObligation> obligations = smtEngine.verifyModuleAndCollectObligations(allNodeTypes);

        return new CheckResult(hir, Collections.unmodifiableMap(checked), obligations);
    }

    private void checkStandalonePolicy(PolicySpec pol) {
        ArtifactDeclAst syntheticOwner = new ArtifactDeclAst(
                List.of(),
                "policy:" + pol.name(),
                List.copyOf(hir.ports().keySet()),
                new TypeSpecAst.RefType("HttpOut", List.of()),
                null,
                List.of(),
                List.of(),
                List.of(),
                new ExprAst.LiteralExpr(new LiteralAst.BoolLit(true)),
                SourceSpan.SYNTHETIC
        );
        Set<String> allCaps = new HashSet<>(hir.ports().keySet());
        for (ErrorArmAst arm : pol.arms()) {
            Map<String, HirType> env = new LinkedHashMap<>();
            Map<String, Sensitivity> sensEnv = new LinkedHashMap<>();
            for (FieldSpec param : pol.params()) {
                env.put(param.name(), param.type());
                if (param.sensitivity() != Sensitivity.NONE) {
                    sensEnv.put(param.name(), param.sensitivity());
                }
            }
            bindErrorArmPattern(arm.pattern(), globalPortErrorVariants, env);
            String armName = (arm.pattern() instanceof PatternAst.VariantPat vp) ? vp.name() : "arm";
            inferExpr(syntheticOwner, armName, arm.handler(), env, Map.of(), sensEnv, allCaps, new LinkedHashMap<>());
        }
    }

    private CheckedArtifactInfo checkArtifact(ArtifactDeclAst art) {
        Set<String> declaredCaps = new HashSet<>(art.capabilities());
        for (String cap : art.capabilities()) {
            if (!hir.ports().containsKey(cap)) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(art.qualifiedName(), "known_port", cap, "Unknown capability port", art.qualifiedName())
                );
            }
        }

        HirType artReturnType = resolveAstType(art.returnType(), art.qualifiedName());
        Map<String, HirType> env = new LinkedHashMap<>();
        Map<String, ConstVal> constEnv = new LinkedHashMap<>();
        Map<String, Sensitivity> sensEnv = new LinkedHashMap<>();
        Map<String, Integer> linearConsumes = new LinkedHashMap<>();
        Map<String, String> linearTypeNames = new LinkedHashMap<>();
        Map<String, Boolean> nodeEarlyExit = new LinkedHashMap<>();
        Set<String> linearTxNodes = new HashSet<>();

        // Check trigger parameters & URL route privacy
        if (art.trigger() instanceof TriggerAst.HttpTrigger http) {
            checkRouteTemplatePrivacy(art, http.pathPattern());
        } else if (art.trigger() instanceof TriggerAst.CallTrigger call) {
            for (ParamDeclAst p : call.params()) {
                HirType pt = resolveAstType(p.type(), art.qualifiedName() + "." + p.name());
                env.put(p.name(), pt);
                Sensitivity ps = HirLowerer.extractSensitivity(p.annotations());
                if (ps != Sensitivity.NONE) {
                    sensEnv.put(p.name(), ps);
                }
                if (pt.isLinear()) {
                    linearConsumes.put(p.name(), 0);
                    linearTypeNames.put(p.name(), pt.display());
                }
            }
        }

        // Validate `use policy` argument expressions on the unexpanded artifact
        ArtifactDeclAst rawArt = rawArtifactByName.get(art.qualifiedName());
        Map<String, NodeDeclAst> rawNodeById = new LinkedHashMap<>();
        if (rawArt != null) {
            for (PolicyRefAst uref : rawArt.usedPolicies()) {
                checkPolicyRefArgs(art, "use_policy", uref, env, constEnv, sensEnv, declaredCaps, linearConsumes);
            }
            for (NodeDeclAst rn : rawArt.nodes()) {
                rawNodeById.put(rn.id(), rn);
            }
        }

        // Preconditions (`req`) are checked in entry scope
        for (OracleAst oracle : art.oracles()) {
            if ("req".equals(oracle.kind())) {
                HirType ot = inferExpr(art, "oracle_req", oracle.expr(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                requireAssignable(art.qualifiedName() + "#oracle", HirType.BOOL, ot);
            }
        }

        for (NodeDeclAst node : art.nodes()) {
            NodeDeclAst rawNode = rawNodeById.get(node.id());
            if (rawNode != null) {
                for (PolicyRefAst nref : rawNode.policyRefs()) {
                    checkPolicyRefArgs(art, node.id(), nref, env, constEnv, sensEnv, declaredCaps, linearConsumes);
                }
            }

            HirType nodeOkType;
            boolean earlyExitArms = true;

            if (node.rhs() instanceof NodeRhsAst.GuardRhs g) {
                HirType condType = inferExpr(art, node.id(), g.condition(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                requireAssignable(art.qualifiedName() + "#" + node.id(), HirType.BOOL, condType);
                ConstVal cv = RefinementValidator.evalConst(g.condition(), constEnv);
                if (cv instanceof ConstVal.Scalar(Object b) && Boolean.FALSE.equals(b)) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.staticRefinementViolation(
                                    art.qualifiedName(), node.id(), node.id(), "guard_true", false, Map.of())
                    );
                }

                List<PatternAst> pats = node.errorArms().stream().map(ErrorArmAst::pattern).toList();
                ExhaustivenessReport rep = MarangetExhaustivenessChecker.checkPortErrorArms(
                        List.of(g.elseError()), List.of(), pats);
                if (!rep.exhaustive()) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.unhandledErrorVariant(
                                    art.qualifiedName(), node.id(), "guard", rep.missingVariants(), Map.of())
                    );
                }
                for (ErrorArmAst arm : node.errorArms()) {
                    HirType ht = inferExpr(art, node.id(), arm.handler(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                    requireAssignable(art.qualifiedName() + "#" + node.id(), artReturnType, ht);
                }
                nodeOkType = HirType.BOOL;
            } else {
                ExprAst rhsExpr = ((NodeRhsAst.ExprRhs) node.rhs()).expr();
                PortCallResolution portCall = tryResolvePortCall(art, node.id(), rhsExpr, env, constEnv, sensEnv, declaredCaps, linearConsumes);
                if (portCall != null) {
                    nodeOkType = portCall.returnType();
                    if ("Auth".equals(portCall.portName())
                            && ("hashPassword".equals(portCall.opSpec().name()) || "issueToken".equals(portCall.opSpec().name()))) {
                        sensEnv.put(node.id(), Sensitivity.SECRET);
                    }
                    List<String> reqVariants = portCall.opSpec().requiredErrors().stream().map(VariantSpec::name).toList();
                    List<String> optVariants = portCall.opSpec().optionalErrors().stream().map(VariantSpec::name).toList();

                    if (!reqVariants.isEmpty() || !node.errorArms().isEmpty()) {
                        List<PatternAst> armPats = node.errorArms().stream().map(ErrorArmAst::pattern).toList();
                        ExhaustivenessReport rep = MarangetExhaustivenessChecker.checkPortErrorArms(
                                reqVariants, optVariants, armPats);
                        if (!rep.exhaustive() || rep.forbiddenErrorWildcard()) {
                            throw new RosettaCompileException(
                                    CompilerDiagnostics.unhandledErrorVariant(
                                            art.qualifiedName(),
                                            node.id(),
                                            portCall.portName() + "." + portCall.opSpec().name(),
                                            rep.missingVariants(),
                                            Map.of()
                                    )
                            );
                        }
                        if (!rep.redundantArms().isEmpty()) {
                            throw new RosettaCompileException(
                                    CompilerDiagnostics.typeError(
                                            art.qualifiedName() + "#" + node.id(),
                                            "non_redundant_arms",
                                            String.join(",", rep.redundantArms()),
                                            "Redundant error arm",
                                            node.id()
                                    )
                            );
                        }
                    }

                    Map<String, VariantSpec> allErrSpecs = new LinkedHashMap<>();
                    portCall.opSpec().requiredErrors().forEach(v -> allErrSpecs.put(v.name(), v));
                    portCall.opSpec().optionalErrors().forEach(v -> allErrSpecs.put(v.name(), v));

                    for (ErrorArmAst arm : node.errorArms()) {
                        Map<String, HirType> armEnv = new LinkedHashMap<>(env);
                        bindErrorArmPattern(arm.pattern(), allErrSpecs, armEnv);
                        HirType ht = inferExpr(art, node.id(), arm.handler(), armEnv, constEnv, sensEnv, declaredCaps, linearConsumes);
                        if (isAssignable(artReturnType, ht)) {
                            if (isAssignable(nodeOkType, ht) && !isHttpOut(artReturnType)) {
                                earlyExitArms = false;
                            }
                        } else if (isAssignable(nodeOkType, ht)) {
                            earlyExitArms = false;
                        } else {
                            requireAssignable(art.qualifiedName() + "#" + node.id(), artReturnType, ht);
                        }
                    }
                } else {
                    if (!node.errorArms().isEmpty()) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(
                                        art.qualifiedName() + "#" + node.id(),
                                        "pure_expr_without_error_arms",
                                        "error_arms",
                                        "Pure node cannot declare error arms",
                                        node.id()
                                )
                        );
                    }
                    nodeOkType = inferExpr(art, node.id(), rhsExpr, env, constEnv, sensEnv, declaredCaps, linearConsumes);
                    constEnv.put(node.id(), RefinementValidator.evalConst(rhsExpr, constEnv));
                    Sensitivity rhsSens = computeExprSensitivity(rhsExpr, env, sensEnv);
                    if (rhsSens != Sensitivity.NONE) {
                        sensEnv.put(node.id(), rhsSens);
                    }
                }
            }

            env.put(node.id(), nodeOkType);
            nodeEarlyExit.put(node.id(), earlyExitArms);
            if (nodeOkType.isLinear()) {
                linearConsumes.put(node.id(), 0);
                linearTypeNames.put(node.id(), nodeOkType.display());
                if (nodeOkType.equals(HirType.SpecialType.TX)) {
                    linearTxNodes.add(node.id());
                }
            }
        }

        HirType emittedType = inferExpr(art, "emit", art.emitExpr(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
        requireAssignable(art.qualifiedName() + "#emit", artReturnType, emittedType);
        RefinementValidator.checkExprRefinement(
                art.qualifiedName(), "emit", "", RefinementValidator.evalConst(art.emitExpr(), constEnv), artReturnType);
        if (art.emitExpr() instanceof ExprAst.IdentExpr id && linearConsumes.containsKey(id.name())) {
            linearConsumes.computeIfPresent(id.name(), (k, v) -> v + 1);
        }

        // Check `inv` and `ens` oracles with full SSA node environment in scope
        Map<String, HirType> oracleEnv = new LinkedHashMap<>(env);
        if (!isHttpOut(artReturnType)) {
            oracleEnv.putIfAbsent("result", artReturnType);
        }
        Map<String, Integer> oracleDummyLinear = new LinkedHashMap<>();
        for (OracleAst oracle : art.oracles()) {
            if ("inv".equals(oracle.kind()) || "ens".equals(oracle.kind())) {
                HirType ot = inferExpr(art, "oracle_" + oracle.kind(), oracle.expr(), oracleEnv, constEnv, sensEnv, declaredCaps, oracleDummyLinear);
                requireAssignable(art.qualifiedName() + "#oracle", HirType.BOOL, ot);
            }
        }

        for (Map.Entry<String, Integer> lin : linearConsumes.entrySet()) {
            if (lin.getValue() != 1) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.linearityViolation(
                                art.qualifiedName(),
                                lin.getKey(),
                                linearTypeNames.getOrDefault(lin.getKey(), "Linear"),
                                lin.getValue()
                        )
                );
            }
        }

        return new CheckedArtifactInfo(
                art.qualifiedName(),
                artReturnType,
                Collections.unmodifiableMap(env),
                Collections.unmodifiableMap(nodeEarlyExit),
                Collections.unmodifiableSet(linearTxNodes)
        );
    }

    private void checkPolicyRefArgs(
            ArtifactDeclAst art,
            String nodeId,
            PolicyRefAst ref,
            Map<String, HirType> env,
            Map<String, ConstVal> constEnv,
            Map<String, Sensitivity> sensEnv,
            Set<String> declaredCaps,
            Map<String, Integer> linearConsumes
    ) {
        PolicySpec ps = hir.policies().get(ref.policyName());
        if (ps == null) {
            return;
        }
        for (int i = 0; i < Math.min(ps.params().size(), ref.args().size()); i++) {
            FieldSpec param = ps.params().get(i);
            ExprAst arg = ref.args().get(i);
            HirType actual = inferExpr(art, nodeId, arg, env, constEnv, sensEnv, declaredCaps, linearConsumes);
            requireAssignable(art.qualifiedName() + "#" + nodeId, param.type(), actual);
        }
    }

    private void checkRouteTemplatePrivacy(ArtifactDeclAst art, String pathPattern) {
        Matcher m = ROUTE_PARAM_PATTERN.matcher(pathPattern);
        while (m.find()) {
            String param = m.group(1);
            Sensitivity sens = tableFieldSensitivities.get(param);
            if (isForbiddenLeakSensitivity(sens)) {
                String firstNode = art.nodes().isEmpty() ? "trigger" : art.nodes().get(0).id();
                throw new RosettaCompileException(
                        CompilerDiagnostics.urlSensitiveField(
                                art.qualifiedName(),
                                firstNode,
                                param,
                                sens.name().toLowerCase(Locale.ROOT),
                                "path." + param
                        )
                );
            }
        }
    }

    private void checkHttpBindPrivacy(ArtifactDeclAst art, String nodeId, String source, HirType targetType) {
        if ("body".equals(source)) {
            return;
        }
        if (targetType instanceof HirType.RecordType rec) {
            for (FieldSpec fs : rec.fields()) {
                if (isForbiddenLeakSensitivity(fs.sensitivity())) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.urlSensitiveField(
                                    art.qualifiedName(),
                                    nodeId,
                                    fs.name(),
                                    fs.sensitivity().name().toLowerCase(Locale.ROOT),
                                    source
                            )
                    );
                }
            }
        } else if (source.startsWith("path.") || source.startsWith("query.")) {
            String param = source.startsWith("path.") ? source.substring(5) : source.substring(6);
            Sensitivity sens = tableFieldSensitivities.get(param);
            if (isForbiddenLeakSensitivity(sens)) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.urlSensitiveField(
                                art.qualifiedName(),
                                nodeId,
                                param,
                                sens.name().toLowerCase(Locale.ROOT),
                                source
                        )
                );
            }
        }
    }

    private void checkHttpFailSensitivity(
            ArtifactDeclAst art,
            String nodeId,
            List<ExprAst> args,
            Map<String, HirType> env,
            Map<String, Sensitivity> sensEnv
    ) {
        for (ExprAst arg : args) {
            Sensitivity taint = computeExprSensitivity(arg, env, sensEnv);
            if (isForbiddenLeakSensitivity(taint)) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.sensitiveErrorLeak(
                                art.qualifiedName(),
                                nodeId,
                                taint.name().toLowerCase(Locale.ROOT)
                        )
                );
            }
        }
    }

    private Sensitivity computeExprSensitivity(
            ExprAst expr,
            Map<String, HirType> env,
            Map<String, Sensitivity> sensEnv
    ) {
        return switch (expr) {
            case ExprAst.LiteralExpr ignored -> Sensitivity.NONE;
            case ExprAst.IdentExpr id -> {
                Sensitivity direct = sensEnv.get(id.name());
                if (direct != null && direct != Sensitivity.NONE) {
                    yield direct;
                }
                HirType t = env.get(id.name());
                if (t instanceof HirType.RecordType rec) {
                    Sensitivity max = Sensitivity.NONE;
                    for (FieldSpec fs : rec.fields()) {
                        max = maxSens(max, fs.sensitivity());
                    }
                    yield max;
                }
                yield Sensitivity.NONE;
            }
            case ExprAst.FieldAccessExpr fa -> {
                if (fa.target() instanceof ExprAst.IdentExpr recId && env.get(recId.name()) instanceof HirType.RecordType rec) {
                    FieldSpec fs = rec.field(fa.field());
                    if (fs != null && fs.sensitivity() != Sensitivity.NONE) {
                        yield fs.sensitivity();
                    }
                }
                yield tableFieldSensitivities.getOrDefault(fa.field(), Sensitivity.NONE);
            }
            case ExprAst.ParenExpr p -> computeExprSensitivity(p.inner(), env, sensEnv);
            case ExprAst.UnaryExpr u -> computeExprSensitivity(u.operand(), env, sensEnv);
            case ExprAst.BinaryExpr b -> maxSens(
                    computeExprSensitivity(b.left(), env, sensEnv),
                    computeExprSensitivity(b.right(), env, sensEnv)
            );
            case ExprAst.IfExpr iff -> maxSens(
                    computeExprSensitivity(iff.thenExpr(), env, sensEnv),
                    computeExprSensitivity(iff.elseExpr(), env, sensEnv)
            );
            case ExprAst.MatchExpr m -> {
                Sensitivity acc = computeExprSensitivity(m.scrutinee(), env, sensEnv);
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    acc = maxSens(acc, computeExprSensitivity(arm.body(), env, sensEnv));
                }
                yield acc;
            }
            case ExprAst.RecordExpr rec -> {
                Sensitivity acc = rec.spread() == null ? Sensitivity.NONE : computeExprSensitivity(rec.spread(), env, sensEnv);
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    acc = maxSens(acc, computeExprSensitivity(fa.value(), env, sensEnv));
                }
                yield acc;
            }
            case ExprAst.CallExpr call -> {
                if (call.callee() instanceof ExprAst.FieldAccessExpr fa
                        && fa.target() instanceof ExprAst.IdentExpr pId
                        && "Auth".equals(pId.name())
                        && ("hashPassword".equals(fa.field()) || "issueToken".equals(fa.field()))) {
                    yield Sensitivity.SECRET;
                }
                Sensitivity acc = Sensitivity.NONE;
                for (ExprAst a : call.args()) {
                    acc = maxSens(acc, computeExprSensitivity(a, env, sensEnv));
                }
                yield acc;
            }
            default -> Sensitivity.NONE;
        };
    }

    private static Sensitivity maxSens(Sensitivity a, Sensitivity b) {
        return rankSens(a) >= rankSens(b) ? a : b;
    }

    private static int rankSens(Sensitivity s) {
        if (s == null) return 0;
        return switch (s) {
            case NONE -> 0;
            case PSEUDO -> 1;
            case PII -> 2;
            case SENSITIVE -> 3;
            case SECRET -> 4;
        };
    }

    private static boolean isForbiddenLeakSensitivity(Sensitivity s) {
        return s == Sensitivity.PII || s == Sensitivity.SENSITIVE || s == Sensitivity.SECRET;
    }

    private record PortCallResolution(
            String portName,
            PortOpSpec opSpec,
            HirType returnType
    ) {
    }

    private PortCallResolution tryResolvePortCall(
            ArtifactDeclAst art,
            String nodeId,
            ExprAst expr,
            Map<String, HirType> env,
            Map<String, ConstVal> constEnv,
            Map<String, Sensitivity> sensEnv,
            Set<String> declaredCaps,
            Map<String, Integer> linearConsumes
    ) {
        if (!(expr instanceof ExprAst.CallExpr call)) {
            return null;
        }
        if (!(call.callee() instanceof ExprAst.FieldAccessExpr fa)) {
            return null;
        }
        if (!(fa.target() instanceof ExprAst.IdentExpr targetIdent)) {
            return null;
        }
        String candidatePort = targetIdent.name();
        if (env.containsKey(candidatePort)) {
            return null;
        }
        PortSpec portSpec = hir.ports().get(candidatePort);
        if (portSpec == null) {
            return null;
        }
        if (!declaredCaps.contains(candidatePort)) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.capabilityDenied(
                            art.qualifiedName(),
                            nodeId,
                            candidatePort,
                            fa.field(),
                            art.capabilities(),
                            Map.of()
                    )
            );
        }

        List<PortOpSpec> overloads = portSpec.overloads(fa.field());
        if (overloads.isEmpty()) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(
                            art.qualifiedName() + "#" + nodeId,
                            "known_op_on_" + candidatePort,
                            fa.field(),
                            "Unknown port operation",
                            nodeId
                    )
            );
        }

        PortOpSpec matched = null;
        for (PortOpSpec cand : overloads) {
            if (cand.params().size() == call.args().size()) {
                matched = cand;
                break;
            }
        }
        if (matched == null) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(
                            art.qualifiedName() + "#" + nodeId,
                            "arity_" + overloads.get(0).params().size(),
                            "arity_" + call.args().size(),
                            "Port op arity mismatch",
                            nodeId
                    )
            );
        }

        Map<String, HirType> typeSubst = new HashMap<>();
        if (!matched.typeParams().isEmpty()) {
            if (call.typeArgs().size() != matched.typeParams().size()) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(
                                art.qualifiedName() + "#" + nodeId,
                                "type_args_" + matched.typeParams().size(),
                                "type_args_" + call.typeArgs().size(),
                                "Missing generic type arguments",
                                nodeId
                        )
                );
            }
            for (int i = 0; i < matched.typeParams().size(); i++) {
                typeSubst.put(matched.typeParams().get(i), resolveAstType(call.typeArgs().get(i), art.qualifiedName() + "#" + nodeId));
            }
        }

        if ("Http".equals(candidatePort)) {
            if ("bind".equals(matched.name()) || "bindOpt".equals(matched.name())) {
                HirType boundTarget = typeSubst.get("T");
                if (call.args().get(0) instanceof ExprAst.LiteralExpr(LiteralAst.StrLit(String source))) {
                    checkHttpBindPrivacy(art, nodeId, source, boundTarget);
                }
            } else if ("fail".equals(matched.name())) {
                checkHttpFailSensitivity(art, nodeId, call.args(), env, sensEnv);
            }
        }

        for (int i = 0; i < call.args().size(); i++) {
            ExprAst argExpr = call.args().get(i);
            HirType expectedParam = substitute(matched.params().get(i).type(), typeSubst);
            HirType actualArg = inferExpr(art, nodeId, argExpr, env, constEnv, sensEnv, declaredCaps, linearConsumes);
            requireAssignable(art.qualifiedName() + "#" + nodeId, expectedParam, actualArg);
            RefinementValidator.checkExprRefinement(
                    art.qualifiedName(), nodeId, "", RefinementValidator.evalConst(argExpr, constEnv), expectedParam);

            if (argExpr instanceof ExprAst.IdentExpr argId && linearConsumes.containsKey(argId.name())) {
                boolean isDbBorrow = "Db".equals(candidatePort) && !"txCommit".equals(matched.name());
                if (!isDbBorrow) {
                    linearConsumes.computeIfPresent(argId.name(), (k, v) -> v + 1);
                }
            }
        }

        return new PortCallResolution(candidatePort, matched, substitute(matched.returnType(), typeSubst));
    }

    private HirType inferExpr(
            ArtifactDeclAst art,
            String nodeId,
            ExprAst expr,
            Map<String, HirType> env,
            Map<String, ConstVal> constEnv,
            Map<String, Sensitivity> sensEnv,
            Set<String> declaredCaps,
            Map<String, Integer> linearConsumes
    ) {
        return switch (expr) {
            case ExprAst.LiteralExpr lit -> switch (lit.literal()) {
                case LiteralAst.BoolLit ignored -> HirType.BOOL;
                case LiteralAst.IntLit ignored -> HirType.INT;
                case LiteralAst.DecLit ignored -> HirType.DEC;
                case LiteralAst.StrLit ignored -> HirType.STR;
            };
            case ExprAst.IdentExpr id -> {
                if ("None".equals(id.name())) {
                    yield new HirType.OptType(HirType.ANY);
                }
                HirType local = env.get(id.name());
                if (local != null) {
                    yield local;
                }
                String enumSchema = enumVariantToSchema.get(id.name());
                if (enumSchema != null) {
                    yield hir.schemas().get(enumSchema);
                }
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(
                                art.qualifiedName() + "#" + nodeId,
                                "bound_identifier",
                                id.name(),
                                "Unbound identifier",
                                nodeId
                        )
                );
            }
            case ExprAst.ParenExpr p -> inferExpr(art, nodeId, p.inner(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
            case ExprAst.RecordExpr rec -> {
                Map<String, FieldSpec> fields = new LinkedHashMap<>();
                if (rec.spread() != null) {
                    HirType spreadType = inferExpr(art, nodeId, rec.spread(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                    if (!(spreadType instanceof HirType.RecordType srec)) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "record", spreadType.display(), "Spread requires record", nodeId)
                        );
                    }
                    fields.putAll(srec.fieldsByName());
                }
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    HirType ft = inferExpr(art, nodeId, fa.value(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                    FieldSpec prev = fields.get(fa.name());
                    Sensitivity valSens = computeExprSensitivity(fa.value(), env, sensEnv);
                    Sensitivity sens = prev != null ? maxSens(prev.sensitivity(), valSens) : valSens;
                    fields.put(fa.name(), new FieldSpec(fa.name(), ft, null, sens, false, null));
                }
                yield new HirType.RecordType("anon$" + nodeId, null, false, List.copyOf(fields.values()));
            }
            case ExprAst.ListExpr lst -> {
                if (lst.elements().isEmpty()) {
                    yield new HirType.ListType(HirType.ANY);
                }
                HirType first = inferExpr(art, nodeId, lst.elements().get(0), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                for (int i = 1; i < lst.elements().size(); i++) {
                    HirType next = inferExpr(art, nodeId, lst.elements().get(i), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                    requireAssignable(art.qualifiedName() + "#" + nodeId, first, next);
                }
                yield new HirType.ListType(first);
            }
            case ExprAst.IfExpr iff -> {
                HirType ct = inferExpr(art, nodeId, iff.cond(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                requireAssignable(art.qualifiedName() + "#" + nodeId, HirType.BOOL, ct);
                HirType tt = inferExpr(art, nodeId, iff.thenExpr(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                HirType et = inferExpr(art, nodeId, iff.elseExpr(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                requireAssignable(art.qualifiedName() + "#" + nodeId, tt, et);
                yield tt;
            }
            case ExprAst.MatchExpr m -> inferMatch(art, nodeId, m, env, constEnv, sensEnv, declaredCaps, linearConsumes);
            case ExprAst.LambdaExpr lam -> {
                Map<String, HirType> lamEnv = new LinkedHashMap<>(env);
                List<HirType> pts = new ArrayList<>(lam.params().size());
                for (ParamDeclAst p : lam.params()) {
                    HirType pt = resolveAstType(p.type(), art.qualifiedName() + "#" + nodeId);
                    pts.add(pt);
                    lamEnv.put(p.name(), pt);
                }
                HirType rt = inferExpr(art, nodeId, lam.body(), lamEnv, constEnv, sensEnv, declaredCaps, linearConsumes);
                yield new HirType.FuncType(pts, rt);
            }
            case ExprAst.UnaryExpr un -> {
                HirType opType = inferExpr(art, nodeId, un.operand(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                if ("!".equals(un.op())) {
                    requireAssignable(art.qualifiedName() + "#" + nodeId, HirType.BOOL, opType);
                    yield HirType.BOOL;
                }
                if (isNumeric(opType)) {
                    yield stripRefinement(opType);
                }
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "numeric", opType.display(), "Invalid unary -", nodeId)
                );
            }
            case ExprAst.BinaryExpr bin -> inferBinary(art, nodeId, bin, env, constEnv, sensEnv, declaredCaps, linearConsumes);
            case ExprAst.FieldAccessExpr fa -> {
                HirType target = inferExpr(art, nodeId, fa.target(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                if (target instanceof HirType.RecordType rec) {
                    FieldSpec fs = rec.field(fa.field());
                    if (fs == null) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "known_field", fa.field(), "Unknown record field", nodeId)
                        );
                    }
                    yield fs.type();
                }
                if (target instanceof HirType.PageType pg) {
                    yield switch (fa.field()) {
                        case "items" -> new HirType.ListType(pg.item());
                        case "page", "size", "totalItems", "totalPages" -> HirType.INT;
                        default -> throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "page_field", fa.field(), "Unknown page field", nodeId)
                        );
                    };
                }
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "record_or_page", target.display(), "Cannot access field", nodeId)
                );
            }
            case ExprAst.CallExpr call -> {
                PortCallResolution pcr = tryResolvePortCall(art, nodeId, call, env, constEnv, sensEnv, declaredCaps, linearConsumes);
                if (pcr != null) {
                    yield pcr.returnType();
                }
                if (call.callee() instanceof ExprAst.IdentExpr id && "Some".equals(id.name()) && call.args().size() == 1) {
                    HirType inner = inferExpr(art, nodeId, call.args().get(0), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                    yield new HirType.OptType(inner);
                }
                HirType fn = inferExpr(art, nodeId, call.callee(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                if (fn instanceof HirType.FuncType ft && ft.params().size() == call.args().size()) {
                    for (int i = 0; i < call.args().size(); i++) {
                        HirType at = inferExpr(art, nodeId, call.args().get(i), env, constEnv, sensEnv, declaredCaps, linearConsumes);
                        requireAssignable(art.qualifiedName() + "#" + nodeId, ft.params().get(i), at);
                    }
                    yield ft.returnType();
                }
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "callable", fn.display(), "Invalid call target", nodeId)
                );
            }
        };
    }

    private HirType inferMatch(
            ArtifactDeclAst art,
            String nodeId,
            ExprAst.MatchExpr m,
            Map<String, HirType> env,
            Map<String, ConstVal> constEnv,
            Map<String, Sensitivity> sensEnv,
            Set<String> declaredCaps,
            Map<String, Integer> linearConsumes
    ) {
        HirType scrutType = inferExpr(art, nodeId, m.scrutinee(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
        Sensitivity scrutSens = computeExprSensitivity(m.scrutinee(), env, sensEnv);
        List<PatternAst> pats = m.arms().stream().map(ExprAst.MatchArmAst::pattern).toList();

        List<String> universe = switch (scrutType) {
            case HirType.OptType ignored -> List.of("Some", "None");
            case HirType.EnumType en -> en.variants();
            case HirType.UnionType un -> un.variants().stream().map(VariantSpec::name).toList();
            case HirType.PrimType p when p.kind() == PrimKind.BOOL -> List.of("true", "false");
            default -> List.of();
        };

        if (!universe.isEmpty()) {
            ExhaustivenessReport rep = MarangetExhaustivenessChecker.checkClosedConstructors(universe, pats);
            if (!rep.exhaustive()) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.unhandledErrorVariant(
                                art.qualifiedName(), nodeId, "match", rep.missingVariants(), Map.of())
                );
            }
            if (!rep.redundantArms().isEmpty()) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(
                                art.qualifiedName() + "#" + nodeId,
                                "non_redundant_match",
                                String.join(",", rep.redundantArms()),
                                "Redundant match arm",
                                nodeId
                        )
                );
            }
        }

        HirType resultType = null;
        for (ExprAst.MatchArmAst arm : m.arms()) {
            Map<String, HirType> armEnv = new LinkedHashMap<>(env);
            Map<String, Sensitivity> armSensEnv = new LinkedHashMap<>(sensEnv);
            bindMatchPattern(arm.pattern(), scrutType, scrutSens, armEnv, armSensEnv);
            HirType bodyType = inferExpr(art, nodeId, arm.body(), armEnv, constEnv, armSensEnv, declaredCaps, linearConsumes);
            if (resultType == null) {
                resultType = bodyType;
            } else {
                requireAssignable(art.qualifiedName() + "#" + nodeId, resultType, bodyType);
            }
        }
        return resultType == null ? HirType.UNIT : resultType;
    }

    private static void bindMatchPattern(
            PatternAst pat,
            HirType scrutType,
            Sensitivity scrutSens,
            Map<String, HirType> armEnv,
            Map<String, Sensitivity> armSensEnv
    ) {
        if (!(pat instanceof PatternAst.VariantPat vp)) {
            return;
        }
        if (scrutType instanceof HirType.OptType opt && "Some".equals(vp.name()) && !vp.bindings().isEmpty()) {
            String b = vp.bindings().get(0);
            if (!"_".equals(b)) {
                armEnv.put(b, opt.element());
                if (scrutSens != Sensitivity.NONE) {
                    armSensEnv.put(b, scrutSens);
                }
            }
        } else if (scrutType instanceof HirType.UnionType un) {
            for (VariantSpec vs : un.variants()) {
                if (vs.name().equals(vp.name())) {
                    for (int i = 0; i < Math.min(vp.bindings().size(), vs.fields().size()); i++) {
                        String b = vp.bindings().get(i);
                        if (!"_".equals(b)) {
                            armEnv.put(b, vs.fields().get(i).type());
                        }
                    }
                }
            }
        }
    }

    private static void bindErrorArmPattern(
            PatternAst pat,
            Map<String, VariantSpec> errSpecs,
            Map<String, HirType> armEnv
    ) {
        if (pat instanceof PatternAst.VariantPat vp) {
            VariantSpec spec = errSpecs.get(vp.name());
            if (spec != null) {
                for (int i = 0; i < Math.min(vp.bindings().size(), spec.fields().size()); i++) {
                    String b = vp.bindings().get(i);
                    if (!"_".equals(b)) {
                        armEnv.put(b, spec.fields().get(i).type());
                    }
                }
            } else {
                // Unknown/custom guard error variant bindings default to str
                for (String b : vp.bindings()) {
                    if (!"_".equals(b)) {
                        armEnv.putIfAbsent(b, HirType.STR);
                    }
                }
            }
        }
    }

    private HirType inferBinary(
            ArtifactDeclAst art,
            String nodeId,
            ExprAst.BinaryExpr bin,
            Map<String, HirType> env,
            Map<String, ConstVal> constEnv,
            Map<String, Sensitivity> sensEnv,
            Set<String> declaredCaps,
            Map<String, Integer> linearConsumes
    ) {
        HirType lt = inferExpr(art, nodeId, bin.left(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
        HirType rt = inferExpr(art, nodeId, bin.right(), env, constEnv, sensEnv, declaredCaps, linearConsumes);
        return switch (bin.op()) {
            case "&&", "||" -> {
                requireAssignable(art.qualifiedName() + "#" + nodeId, HirType.BOOL, lt);
                requireAssignable(art.qualifiedName() + "#" + nodeId, HirType.BOOL, rt);
                yield HirType.BOOL;
            }
            case "==", "!=" -> {
                if (!isAssignable(lt, rt) && !isAssignable(rt, lt)) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, lt.display(), rt.display(), "Incompatible equality operands", nodeId)
                    );
                }
                yield HirType.BOOL;
            }
            case "<", "<=", ">", ">=" -> {
                if (!isNumeric(lt) || !isNumeric(rt)) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "numeric", lt.display() + "," + rt.display(), "Comparison requires numeric operands", nodeId)
                    );
                }
                yield HirType.BOOL;
            }
            case "+" -> {
                if ((isString(lt) && isStringConcatable(rt)) || (isStringConcatable(lt) && isString(rt))) {
                    yield HirType.STR;
                }
                if (isNumeric(lt) && isNumeric(rt)) {
                    yield widenNumeric(lt, rt);
                }
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "numeric_or_str", lt.display() + "+" + rt.display(), "Invalid + operands", nodeId)
                );
            }
            case "-", "*", "/", "%" -> {
                if (isNumeric(lt) && isNumeric(rt)) {
                    yield widenNumeric(lt, rt);
                }
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "numeric", lt.display() + bin.op() + rt.display(), "Invalid arithmetic operands", nodeId)
                );
            }
            default -> throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(art.qualifiedName() + "#" + nodeId, "binary_op", bin.op(), "Unknown operator", nodeId)
            );
        };
    }

    private HirType resolveAstType(TypeSpecAst spec, String ctx) {
        return switch (spec) {
            case TypeSpecAst.PrimType p -> HirLowerer.lowerPrimTypePublic(p, ctx);
            case TypeSpecAst.ContainerType c -> switch (c.kind()) {
                case "opt" -> new HirType.OptType(resolveAstType(c.args().get(0), ctx));
                case "list" -> new HirType.ListType(resolveAstType(c.args().get(0), ctx));
                case "page" -> new HirType.PageType(resolveAstType(c.args().get(0), ctx));
                case "map" -> new HirType.MapType(resolveAstType(c.args().get(0), ctx), resolveAstType(c.args().get(1), ctx));
                default -> HirType.ANY;
            };
            case TypeSpecAst.RefType ref -> switch (ref.name()) {
                case "HttpOut" -> HirType.SpecialType.HTTP_OUT;
                case "FieldViolation" -> HirType.SpecialType.FIELD_VIOLATION;
                case "Tx" -> HirType.SpecialType.TX;
                default -> {
                    HirType s = hir.schemas().get(ref.name());
                    if (s == null) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(ctx, "declared_type", ref.name(), "Unknown type reference", ctx)
                        );
                    }
                    yield s;
                }
            };
            default -> HirType.ANY;
        };
    }

    private static HirType substitute(HirType type, Map<String, HirType> subst) {
        if (subst.isEmpty()) {
            return type;
        }
        return switch (type) {
            case HirType.TypeVar tv -> subst.getOrDefault(tv.name(), HirType.ANY);
            case HirType.OptType opt -> new HirType.OptType(substitute(opt.element(), subst));
            case HirType.ListType lst -> new HirType.ListType(substitute(lst.element(), subst));
            case HirType.PageType pg -> new HirType.PageType(substitute(pg.item(), subst));
            case HirType.MapType mp -> new HirType.MapType(substitute(mp.key(), subst), substitute(mp.value(), subst));
            default -> type;
        };
    }

    private static void requireAssignable(String origin, HirType expected, HirType actual) {
        if (!isAssignable(expected, actual)) {
            String target = origin.contains("#") ? origin.substring(origin.indexOf('#') + 1) : origin;
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(origin, expected.display(), actual.display(), "Type mismatch", target)
            );
        }
    }

    public static boolean isAssignable(HirType expected, HirType actual) {
        if (expected.equals(actual)) {
            return true;
        }
        if (expected instanceof HirType.PrimType ep && ep.kind() == PrimKind.ANY) {
            return true;
        }
        if (actual instanceof HirType.PrimType ap && ap.kind() == PrimKind.ANY) {
            return true;
        }
        if (expected instanceof HirType.PrimType ep && actual instanceof HirType.PrimType ap) {
            if (ep.kind() == ap.kind()) {
                return true;
            }
            return ep.kind() == PrimKind.DEC && ap.kind() == PrimKind.INT;
        }
        if (expected instanceof HirType.OptType eo && actual instanceof HirType.OptType ao) {
            return isAssignable(eo.element(), ao.element());
        }
        if (expected instanceof HirType.ListType el && actual instanceof HirType.ListType al) {
            return isAssignable(el.element(), al.element());
        }
        if (expected instanceof HirType.MapType em && actual instanceof HirType.MapType am) {
            return isAssignable(em.key(), am.key()) && isAssignable(em.value(), am.value());
        }
        if (expected instanceof HirType.MapType em && actual instanceof HirType.RecordType ar) {
            if (!isString(em.key())) {
                return false;
            }
            for (FieldSpec af : ar.fields()) {
                if (!isAssignable(em.value(), af.type())) {
                    return false;
                }
            }
            return true;
        }
        if (expected instanceof HirType.PageType epg && actual instanceof HirType.PageType apg) {
            return isAssignable(epg.item(), apg.item());
        }
        if (expected instanceof HirType.EnumType ee && actual instanceof HirType.EnumType ae) {
            return ee.name().equals(ae.name());
        }
        if (expected instanceof HirType.RecordType er && actual instanceof HirType.RecordType ar) {
            for (FieldSpec af : ar.fields()) {
                FieldSpec ef = er.field(af.name());
                if (ef == null) {
                    return false;
                }
                if (!isAssignable(ef.type(), af.type())) {
                    return false;
                }
            }
            for (FieldSpec ef : er.fields()) {
                if (ef.isRequired() && ar.field(ef.name()) == null) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isHttpOut(HirType t) {
        return t instanceof HirType.SpecialType sp && "HttpOut".equals(sp.name());
    }

    private static boolean isString(HirType t) {
        return t instanceof HirType.PrimType p && p.kind() == PrimKind.STR;
    }

    private static boolean isStringConcatable(HirType t) {
        if (t instanceof HirType.EnumType) {
            return true;
        }
        if (t instanceof HirType.PrimType p) {
            return switch (p.kind()) {
                case STR, UUID, INT, DEC, BOOL, TIME -> true;
                default -> false;
            };
        }
        return false;
    }

    private static boolean isNumeric(HirType t) {
        return t instanceof HirType.PrimType p && (p.kind() == PrimKind.INT || p.kind() == PrimKind.DEC);
    }

    private static HirType stripRefinement(HirType t) {
        if (t instanceof HirType.PrimType p) {
            return p.kind() == PrimKind.DEC ? HirType.DEC : HirType.INT;
        }
        return t;
    }

    private static HirType widenNumeric(HirType a, HirType b) {
        if ((a instanceof HirType.PrimType pa && pa.kind() == PrimKind.DEC)
                || (b instanceof HirType.PrimType pb && pb.kind() == PrimKind.DEC)) {
            return HirType.DEC;
        }
        return HirType.INT;
    }
}
