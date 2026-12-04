package dev.rosetta.compiler.smt;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.OracleAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hir.HirLowerer;
import dev.rosetta.compiler.hir.HirModule;
import dev.rosetta.compiler.hir.HirModule.PortOpSpec;
import dev.rosetta.compiler.hir.HirModule.PortSpec;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;
import dev.rosetta.compiler.smt.SmtObligation.ObligationKind;
import dev.rosetta.compiler.smt.SmtObligation.SmtSolverResult;
import dev.rosetta.compiler.smt.SmtObligation.SolverStatus;
import dev.rosetta.compiler.syntax.CanonicalFormatter;
import dev.rosetta.runtime.core.Sensitivity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compile-time SMT Verification Condition (VC) generator and proof engine ({@code stage: "SMT"}):
 * encodes Rosetta SSA dataflow graphs, type/port refinements, state-machine guards, and
 * {@code req}/{@code inv}/{@code ens} oracles into {@link SmtObligation}s discharged by
 * {@link DeterministicSmtSolver}.
 */
public final class SmtVerificationEngine {

    private final HirModule hir;
    private final DeterministicSmtSolver solver;
    private final Map<String, String> enumVariantToSchema = new LinkedHashMap<>();
    private final Map<String, Sensitivity> globalFieldSensitivities = new LinkedHashMap<>();

    public SmtVerificationEngine(HirModule hir) {
        this(hir, new DeterministicSmtSolver());
    }

    public SmtVerificationEngine(HirModule hir, DeterministicSmtSolver solver) {
        this.hir = hir;
        this.solver = solver;
        for (Map.Entry<String, HirType> e : hir.schemas().entrySet()) {
            if (e.getValue() instanceof HirType.EnumType en) {
                for (String v : en.variants()) {
                    enumVariantToSchema.putIfAbsent(v, en.name());
                }
            } else if (e.getValue() instanceof HirType.RecordType rec) {
                for (FieldSpec fs : rec.fields()) {
                    if (fs.sensitivity() != Sensitivity.NONE) {
                        globalFieldSensitivities.putIfAbsent(fs.name(), fs.sensitivity());
                    }
                }
            }
        }
    }

    public List<SmtObligation> verifyModuleAndCollectObligations(Map<String, Map<String, HirType>> artifactNodeTypes) {
        List<SmtObligation> allObligations = new ArrayList<>();
        for (ArtifactDeclAst art : hir.artifacts()) {
            Map<String, HirType> nodeTypes = artifactNodeTypes.getOrDefault(art.qualifiedName(), Map.of());
            allObligations.addAll(verifyArtifact(art, nodeTypes));
        }
        return List.copyOf(allObligations);
    }

    public List<SmtObligation> verifyArtifact(ArtifactDeclAst art, Map<String, HirType> nodeTypes) {
        SymCtx ctx = new SymCtx(art.qualifiedName(), nodeTypes);
        List<SmtObligation> generated = new ArrayList<>();

        // 1. Bind call-trigger parameters and their type refinements
        if (art.trigger() instanceof TriggerAst.CallTrigger call) {
            for (ParamDeclAst p : call.params()) {
                HirType pt = nodeTypes.get(p.name());
                Sensitivity ps = HirLowerer.extractSensitivity(p.annotations());
                if (pt != null) {
                    ctx.bindSymbol(p.name(), pt, ps);
                }
            }
        }

        // 2. Assume `req` preconditions
        for (OracleAst oracle : art.oracles()) {
            if ("req".equals(oracle.kind())) {
                SmtExpr reqExpr = translateExpr(oracle.expr(), ctx);
                if (reqExpr != null) {
                    ctx.assumptions.add(reqExpr);
                }
            }
        }

        List<OracleAst> invOracles = art.oracles().stream().filter(o -> "inv".equals(o.kind())).toList();
        List<OracleAst> ensOracles = art.oracles().stream().filter(o -> "ens".equals(o.kind())).toList();
        Set<String> nonEmptyByteVars = new HashSet<>();

        // 3. Step through SSA nodes in topological order
        for (NodeDeclAst node : art.nodes()) {
            HirType nType = nodeTypes.getOrDefault(node.id(), HirType.ANY);

            if (node.rhs() instanceof NodeRhsAst.GuardRhs g) {
                SmtExpr condSmt = translateExpr(g.condition(), ctx);
                if (condSmt != null) {
                    SmtObligation reachOb = ctx.buildObligation(
                            node.id(),
                            ObligationKind.GUARD_REACHABILITY,
                            CanonicalFormatter.formatExpr(g.condition()),
                            condSmt,
                            List.of("replace_node", node.id())
                    );
                    generated.add(reachOb);
                    dischargeOrThrow(reachOb);

                    // Guard holds on the continuation path!
                    ctx.assumptions.add(condSmt);
                }
                ctx.bindSymbol(node.id(), HirType.BOOL, Sensitivity.NONE);
                ctx.assumptions.add(new SmtExpr.Cmp("==", new SmtExpr.Var(node.id(), SmtSort.BOOL), SmtExpr.TRUE));
                continue;
            }

            ExprAst rhs = ((NodeRhsAst.ExprRhs) node.rhs()).expr();
            PortCallInfo pc = matchPortCall(rhs, ctx.boundRootNames);

            if (pc != null) {
                // Check state-machine / domain `inv` BEFORE executing state-mutating Port ops!
                if (isMutationPortCall(pc)) {
                    for (OracleAst inv : invOracles) {
                        if (allFreeVarsBound(inv.expr(), ctx.boundRootNames)) {
                            SmtExpr invGoal = translateExpr(inv.expr(), ctx);
                            if (invGoal != null) {
                                String desc = formatSanitizedDesc(inv.expr(), ctx);
                                SmtObligation invOb = ctx.buildObligation(
                                        node.id(),
                                        ObligationKind.INVARIANT,
                                        desc,
                                        invGoal,
                                        List.of("set_guard", art.qualifiedName(), node.id())
                                );
                                generated.add(invOb);
                                dischargeOrThrow(invOb);
                            }
                        }
                    }
                }

                // Check symbolic refinement obligations on Port arguments (e.g. Db.insert[T], Db.updateOptimistic[T], Db.updateBy[T])
                checkPortCallRefinements(art, node.id(), pc, ctx, generated);

                // Bind port return value & post-state axioms
                ctx.bindSymbol(node.id(), nType, inferPortReturnSensitivity(pc));
                injectPortPostAxioms(node.id(), nType, pc, nonEmptyByteVars, ctx);
            } else {
                // Pure SSA node: bind symbol + structural definition equality
                Sensitivity exprSens = inferExprSensitivity(rhs, ctx);
                ctx.bindSymbol(node.id(), nType, exprSens);
                bindPureNodeEquality(node.id(), nType, rhs, nonEmptyByteVars, ctx);
            }
        }

        // 4. Check symbolic refinement on `emit` against artifact returnType
        HirType artRetType = resolveReturnType(art, nodeTypes);
        checkValueRefinement(nodeIdForEmit(), "", art.emitExpr(), artRetType, ctx, generated);

        // 5. Verify all `inv` and `ens` oracles at `emit`
        if (art.emitExpr() != null && !(artRetType instanceof HirType.SpecialType)) {
            ctx.bindSymbol("result", artRetType, inferExprSensitivity(art.emitExpr(), ctx));
            bindPureNodeEquality("result", artRetType, art.emitExpr(), nonEmptyByteVars, ctx);
        }
        for (OracleAst inv : invOracles) {
            SmtExpr invGoal = translateExpr(inv.expr(), ctx);
            if (invGoal != null) {
                String desc = formatSanitizedDesc(inv.expr(), ctx);
                SmtObligation ob = ctx.buildObligation(
                        "emit",
                        ObligationKind.INVARIANT,
                        desc,
                        invGoal,
                        List.of("set_guard", art.qualifiedName(), "emit")
                );
                generated.add(ob);
                dischargeOrThrow(ob);
            }
        }
        for (OracleAst ens : ensOracles) {
            SmtExpr ensGoal = translateExpr(ens.expr(), ctx);
            if (ensGoal != null) {
                String desc = formatSanitizedDesc(ens.expr(), ctx);
                SmtObligation ob = ctx.buildObligation(
                        "emit",
                        ObligationKind.POSTCONDITION,
                        desc,
                        ensGoal,
                        List.of("replace_emit", art.qualifiedName())
                );
                generated.add(ob);
                dischargeOrThrow(ob);
            }
        }

        return generated;
    }

    private String formatSanitizedDesc(ExprAst expr, SymCtx ctx) {
        return CanonicalFormatter.formatExpr(sanitizeExprLiterals(expr, ctx, Sensitivity.NONE));
    }

    private ExprAst sanitizeExprLiterals(ExprAst expr, SymCtx ctx, Sensitivity inheritedSens) {
        return switch (expr) {
            case ExprAst.LiteralExpr lit -> {
                if (lit.literal() instanceof LiteralAst.StrLit && SmtObligation.requiresGdprRedaction(inheritedSens)) {
                    yield new ExprAst.LiteralExpr(new LiteralAst.StrLit(SmtObligation.redactPlaceholder(inheritedSens)));
                }
                yield lit;
            }
            case ExprAst.ParenExpr p -> new ExprAst.ParenExpr(sanitizeExprLiterals(p.inner(), ctx, inheritedSens));
            case ExprAst.UnaryExpr u -> new ExprAst.UnaryExpr(u.op(), sanitizeExprLiterals(u.operand(), ctx, inheritedSens));
            case ExprAst.BinaryExpr b -> {
                Sensitivity combined = maxSens(inheritedSens,
                        maxSens(inferExprSensitivity(b.left(), ctx), inferExprSensitivity(b.right(), ctx)));
                yield new ExprAst.BinaryExpr(
                        b.op(),
                        sanitizeExprLiterals(b.left(), ctx, combined),
                        sanitizeExprLiterals(b.right(), ctx, combined)
                );
            }
            case ExprAst.IfExpr iff -> new ExprAst.IfExpr(
                    sanitizeExprLiterals(iff.cond(), ctx, Sensitivity.NONE),
                    sanitizeExprLiterals(iff.thenExpr(), ctx, inheritedSens),
                    sanitizeExprLiterals(iff.elseExpr(), ctx, inheritedSens)
            );
            default -> expr;
        };
    }

    private void dischargeOrThrow(SmtObligation ob) {
        SmtSolverResult res = solver.solve(ob);
        if (res.status() == SolverStatus.UNKNOWN) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.smtUndecidable(ob.artifactName(), ob.nodeId(), ob.description(), res.reason())
            );
        }
        if (ob.kind() == ObligationKind.GUARD_REACHABILITY) {
            if (res.status() == SolverStatus.UNSAT) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.smtViolation(
                                "UNREACHABLE_GUARD",
                                ob.artifactName(),
                                ob.nodeId(),
                                "reachable:" + ob.description(),
                                Map.of(ob.nodeId(), false),
                                ob.causalSlice(),
                                ob.repairHint()
                        )
                );
            }
        } else if (res.status() == SolverStatus.SAT) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.smtViolation(
                            "INVARIANT",
                            ob.artifactName(),
                            ob.nodeId(),
                            ob.description(),
                            res.sanitizedModel(),
                            ob.causalSlice(),
                            ob.repairHint()
                    )
            );
        }
    }

    private void checkPortCallRefinements(
            ArtifactDeclAst art,
            String nodeId,
            PortCallInfo pc,
            SymCtx ctx,
            List<SmtObligation> generated
    ) {
        // When Db.insert[T], Db.updateOptimistic[T], or Db.updateBy[T] passes a row/patch record,
        // verify every field present in the row/patch against table schema T's field refinements!
        if ("Db".equals(pc.portName) && pc.schemaTypeArg instanceof HirType.RecordType tableRec) {
            ExprAst payloadArg = switch (pc.opName) {
                case "insert" -> pc.args.get(pc.args.size() - 1);
                case "updateOptimistic", "updateBy" -> pc.args.get(pc.args.size() - 1);
                default -> null;
            };
            if (payloadArg != null) {
                checkRecordFieldsAgainstSchema(nodeId, payloadArg, tableRec, ctx, generated);
            }
        }
        for (int i = 0; i < Math.min(pc.args.size(), pc.opSpec.params().size()); i++) {
            HirType pType = pc.opSpec.params().get(i).type();
            if (pType instanceof HirType.TypeVar && pc.schemaTypeArg != null) {
                pType = pc.schemaTypeArg;
            }
            checkValueRefinement(nodeId, pc.opSpec.params().get(i).name(), pc.args.get(i), pType, ctx, generated);
        }
    }

    private void checkRecordFieldsAgainstSchema(
            String nodeId,
            ExprAst payloadExpr,
            HirType.RecordType targetSchema,
            SymCtx ctx,
            List<SmtObligation> generated
    ) {
        if (payloadExpr instanceof ExprAst.RecordExpr recExpr) {
            for (ExprAst.FieldAssignAst fa : recExpr.fields()) {
                FieldSpec fs = targetSchema.field(fa.name());
                if (fs != null) {
                    checkValueRefinement(nodeId, fa.name(), fa.value(), fs.type(), ctx, generated);
                }
            }
        } else if (payloadExpr instanceof ExprAst.IdentExpr id) {
            for (FieldSpec fs : targetSchema.fields()) {
                String sym = id.name() + "." + fs.name();
                if (ctx.declarations.containsKey(sym)) {
                    ExprAst fieldAccess = new ExprAst.FieldAccessExpr(id, fs.name());
                    checkValueRefinement(nodeId, sym, fieldAccess, fs.type(), ctx, generated);
                }
            }
        }
    }

    private void checkValueRefinement(
            String nodeId,
            String fieldPath,
            ExprAst expr,
            HirType targetType,
            SymCtx ctx,
            List<SmtObligation> generated
    ) {
        if (expr == null || targetType == null) {
            return;
        }
        if (targetType instanceof HirType.RecordType rec && expr instanceof ExprAst.RecordExpr recExpr) {
            for (ExprAst.FieldAssignAst fa : recExpr.fields()) {
                FieldSpec fs = rec.field(fa.name());
                if (fs != null) {
                    String sub = fieldPath.isEmpty() ? fa.name() : fieldPath + "." + fa.name();
                    checkValueRefinement(nodeId, sub, fa.value(), fs.type(), ctx, generated);
                }
            }
            return;
        }
        if (!(targetType instanceof HirType.PrimType prim) || prim.refinement().isEmpty()) {
            return;
        }
        SmtExpr term = translateExpr(expr, ctx);
        if (term == null) {
            return;
        }
        String label = fieldPath.isEmpty() ? nodeId : fieldPath;
        RefinementSpec ref = prim.refinement();
        List<NamedGoal> goals = buildRefinementGoals(label, term, prim.kind(), ref);
        for (NamedGoal ng : goals) {
            SmtObligation ob = ctx.buildObligation(
                    nodeId,
                    ObligationKind.REFINEMENT,
                    ng.desc,
                    ng.goal,
                    List.of("replace_node", nodeId, label)
            );
            generated.add(ob);
            dischargeOrThrow(ob);
        }
    }

    private record NamedGoal(String desc, SmtExpr goal) {
    }

    private static List<NamedGoal> buildRefinementGoals(
            String label,
            SmtExpr term,
            PrimKind kind,
            RefinementSpec ref
    ) {
        List<NamedGoal> out = new ArrayList<>();
        if (kind == PrimKind.INT) {
            if (ref.minInt() != null) {
                out.add(new NamedGoal(label + ">=" + ref.minInt(),
                        new SmtExpr.Cmp(">=", term, new SmtExpr.IntLit(ref.minInt()))));
            }
            if (ref.maxInt() != null) {
                out.add(new NamedGoal(label + "<=" + ref.maxInt(),
                        new SmtExpr.Cmp("<=", term, new SmtExpr.IntLit(ref.maxInt()))));
            }
        } else if (kind == PrimKind.DEC) {
            if (ref.minDec() != null) {
                out.add(new NamedGoal(label + ">=" + ref.minDec().toPlainString(),
                        new SmtExpr.Cmp(">=", term, new SmtExpr.RealLit(ref.minDec()))));
            }
            if (ref.exclusiveMinDec() != null) {
                out.add(new NamedGoal(label + ">" + ref.exclusiveMinDec().toPlainString(),
                        new SmtExpr.Cmp(">", term, new SmtExpr.RealLit(ref.exclusiveMinDec()))));
            }
            if (ref.maxDec() != null) {
                out.add(new NamedGoal(label + "<=" + ref.maxDec().toPlainString(),
                        new SmtExpr.Cmp("<=", term, new SmtExpr.RealLit(ref.maxDec()))));
            }
            if (ref.exclusiveMaxDec() != null) {
                out.add(new NamedGoal(label + "<" + ref.exclusiveMaxDec().toPlainString(),
                        new SmtExpr.Cmp("<", term, new SmtExpr.RealLit(ref.exclusiveMaxDec()))));
            }
        } else if (kind == PrimKind.STR) {
            SmtExpr lenTerm = new SmtExpr.StrLen(term);
            if (ref.minLen() != null) {
                out.add(new NamedGoal("len(" + label + ")>=" + ref.minLen(),
                        new SmtExpr.Cmp(">=", lenTerm, new SmtExpr.IntLit(ref.minLen()))));
            }
            if (ref.maxLen() != null) {
                out.add(new NamedGoal("len(" + label + ")<=" + ref.maxLen(),
                        new SmtExpr.Cmp("<=", lenTerm, new SmtExpr.IntLit(ref.maxLen()))));
            }
        }
        return out;
    }

    private void injectPortPostAxioms(
            String nodeId,
            HirType nType,
            PortCallInfo pc,
            Set<String> nonEmptyByteVars,
            SymCtx ctx
    ) {
        if ("Auth".equals(pc.portName) && "hashPassword".equals(pc.opName)) {
            SmtExpr len = new SmtExpr.StrLen(new SmtExpr.Var(nodeId, SmtSort.STR));
            ctx.assumptions.add(new SmtExpr.Cmp(">=", len, new SmtExpr.IntLit(32)));
            ctx.assumptions.add(new SmtExpr.Cmp("<=", len, new SmtExpr.IntLit(255)));
        } else if ("Auth".equals(pc.portName) && "issueToken".equals(pc.opName)) {
            SmtExpr len = new SmtExpr.StrLen(new SmtExpr.Var(nodeId, SmtSort.STR));
            ctx.assumptions.add(new SmtExpr.Cmp(">=", len, new SmtExpr.IntLit(32)));
            ctx.assumptions.add(new SmtExpr.Cmp("<=", len, new SmtExpr.IntLit(512)));
        } else if ("Str".equals(pc.portName) && "slugify".equals(pc.opName)) {
            SmtExpr len = new SmtExpr.StrLen(new SmtExpr.Var(nodeId, SmtSort.STR));
            ctx.assumptions.add(new SmtExpr.Cmp(">=", len, new SmtExpr.IntLit(1)));
            ctx.assumptions.add(new SmtExpr.Cmp("<=", len, new SmtExpr.IntLit(140)));
        } else if ("Codec".equals(pc.portName)
                && ("toJson".equals(pc.opName) || "toCsv".equals(pc.opName) || "toMarkdown".equals(pc.opName))) {
            nonEmptyByteVars.add(nodeId);
        } else if ("Fs".equals(pc.portName) && "writeAtomic".equals(pc.opName) && pc.args.size() >= 2) {
            if (isKnownNonEmptyPayload(pc.args.get(1), nonEmptyByteVars)) {
                ctx.assumptions.add(new SmtExpr.Cmp(">=", new SmtExpr.Var(nodeId, SmtSort.INT), new SmtExpr.IntLit(1)));
            }
        } else if ("Db".equals(pc.portName) && "updateOptimistic".equals(pc.opName)
                && nType instanceof HirType.RecordType rec && rec.field("version") != null) {
            ExprAst expVerArg = pc.args.get(pc.args.size() - 2);
            SmtExpr expVer = translateExpr(expVerArg, ctx);
            String verSym = nodeId + ".version";
            if (expVer != null && ctx.declarations.containsKey(verSym)) {
                ctx.assumptions.add(new SmtExpr.Cmp("==",
                        new SmtExpr.Var(verSym, SmtSort.INT),
                        new SmtExpr.Arith("+", expVer, new SmtExpr.IntLit(1), SmtSort.INT)));
            }
        }
    }

    private static boolean isKnownNonEmptyPayload(ExprAst expr, Set<String> nonEmptyByteVars) {
        if (expr instanceof ExprAst.IdentExpr id) {
            return nonEmptyByteVars.contains(id.name());
        }
        if (expr instanceof ExprAst.MatchExpr m) {
            return !m.arms().isEmpty() && m.arms().stream().allMatch(a -> isKnownNonEmptyPayload(a.body(), nonEmptyByteVars));
        }
        if (expr instanceof ExprAst.CallExpr call
                && call.callee() instanceof ExprAst.FieldAccessExpr fa
                && fa.target() instanceof ExprAst.IdentExpr p
                && "Codec".equals(p.name())) {
            return true;
        }
        return false;
    }

    private void bindPureNodeEquality(
            String nodeId,
            HirType nType,
            ExprAst rhs,
            Set<String> nonEmptyByteVars,
            SymCtx ctx
    ) {
        if (isKnownNonEmptyPayload(rhs, nonEmptyByteVars)) {
            nonEmptyByteVars.add(nodeId);
        }
        if (nType instanceof HirType.RecordType && rhs instanceof ExprAst.RecordExpr recExpr) {
            Map<String, ExprAst> effectiveFields = new LinkedHashMap<>();
            if (recExpr.spread() instanceof ExprAst.IdentExpr spreadId) {
                HirType spreadType = ctx.nodeTypes.get(spreadId.name());
                if (spreadType instanceof HirType.RecordType srec) {
                    for (FieldSpec fs : srec.fields()) {
                        effectiveFields.put(fs.name(), new ExprAst.FieldAccessExpr(spreadId, fs.name()));
                    }
                }
            }
            for (ExprAst.FieldAssignAst fa : recExpr.fields()) {
                effectiveFields.put(fa.name(), fa.value());
            }
            for (Map.Entry<String, ExprAst> fe : effectiveFields.entrySet()) {
                String fSym = nodeId + "." + fe.getKey();
                SmtSort fSort = ctx.declarations.get(fSym);
                if (fSort != null) {
                    SmtExpr fVal = translateExpr(fe.getValue(), ctx);
                    if (fVal != null) {
                        ctx.assumptions.add(new SmtExpr.Cmp("==", new SmtExpr.Var(fSym, fSort), fVal));
                    }
                }
            }
            return;
        }

        SmtSort sort = ctx.declarations.get(nodeId);
        if (sort != null) {
            SmtExpr rhsSmt = translateExpr(rhs, ctx);
            if (rhsSmt != null) {
                ctx.assumptions.add(new SmtExpr.Cmp("==", new SmtExpr.Var(nodeId, sort), rhsSmt));
            }
        }
    }

    private SmtExpr translateExpr(ExprAst expr, SymCtx ctx) {
        return switch (expr) {
            case ExprAst.LiteralExpr lit -> switch (lit.literal()) {
                case LiteralAst.BoolLit b -> new SmtExpr.BoolLit(b.value());
                case LiteralAst.IntLit i -> new SmtExpr.IntLit(i.value());
                case LiteralAst.DecLit d -> new SmtExpr.RealLit(d.value());
                case LiteralAst.StrLit s -> new SmtExpr.StrLit(s.value());
            };
            case ExprAst.IdentExpr id -> {
                SmtSort sort = ctx.declarations.get(id.name());
                if (sort != null) {
                    yield new SmtExpr.Var(id.name(), sort);
                }
                String enumSchema = enumVariantToSchema.get(id.name());
                if (enumSchema != null) {
                    yield new SmtExpr.EnumLit(enumSchema, id.name());
                }
                yield null;
            }
            case ExprAst.ParenExpr p -> translateExpr(p.inner(), ctx);
            case ExprAst.FieldAccessExpr fa -> {
                if (fa.target() instanceof ExprAst.IdentExpr recId) {
                    String sym = recId.name() + "." + fa.field();
                    SmtSort sort = ctx.declarations.get(sym);
                    if (sort != null) {
                        yield new SmtExpr.Var(sym, sort);
                    }
                }
                yield null;
            }
            case ExprAst.UnaryExpr un -> {
                SmtExpr op = translateExpr(un.operand(), ctx);
                if (op == null) yield null;
                if ("!".equals(un.op())) {
                    yield new SmtExpr.Not(op);
                }
                SmtSort sort = inferSmtSort(op);
                yield new SmtExpr.Neg(op, sort == null ? SmtSort.INT : sort);
            }
            case ExprAst.BinaryExpr bin -> {
                SmtExpr l = translateExpr(bin.left(), ctx);
                SmtExpr r = translateExpr(bin.right(), ctx);
                if (l == null || r == null) yield null;
                yield switch (bin.op()) {
                    case "&&" -> new SmtExpr.And(List.of(l, r));
                    case "||" -> new SmtExpr.Or(List.of(l, r));
                    case "==", "!=", "<", "<=", ">", ">=" -> {
                        boolean sens = isExprSensitive(bin.left(), ctx) || isExprSensitive(bin.right(), ctx);
                        SmtExpr sl = (sens && l instanceof SmtExpr.StrLit st) ? new SmtExpr.StrLit(st.value(), true) : l;
                        SmtExpr sr = (sens && r instanceof SmtExpr.StrLit st) ? new SmtExpr.StrLit(st.value(), true) : r;
                        yield new SmtExpr.Cmp(bin.op(), sl, sr);
                    }
                    case "+", "-", "*" -> {
                        SmtSort ls = inferSmtSort(l);
                        SmtSort rs = inferSmtSort(r);
                        if ("+".equals(bin.op()) && (ls instanceof SmtSort.StrSort || rs instanceof SmtSort.StrSort)) {
                            yield null;
                        }
                        SmtSort numSort = (ls instanceof SmtSort.RealSort || rs instanceof SmtSort.RealSort)
                                ? SmtSort.REAL : SmtSort.INT;
                        if ("*".equals(bin.op()) && !isScalarLiteral(l) && !isScalarLiteral(r)) {
                            yield new SmtExpr.NonlinearTerm(CanonicalFormatter.formatExpr(bin), numSort);
                        }
                        yield new SmtExpr.Arith(bin.op(), l, r, numSort);
                    }
                    case "/", "%" -> {
                        SmtSort ls = inferSmtSort(l);
                        SmtSort numSort = ls instanceof SmtSort.RealSort ? SmtSort.REAL : SmtSort.INT;
                        yield new SmtExpr.NonlinearTerm(CanonicalFormatter.formatExpr(bin), numSort);
                    }
                    default -> null;
                };
            }
            case ExprAst.IfExpr iff -> {
                SmtExpr c = translateExpr(iff.cond(), ctx);
                SmtExpr t = translateExpr(iff.thenExpr(), ctx);
                SmtExpr e = translateExpr(iff.elseExpr(), ctx);
                SmtSort s = t != null ? inferSmtSort(t) : null;
                yield (c != null && t != null && e != null && s != null) ? new SmtExpr.Ite(c, t, e, s) : null;
            }
            case ExprAst.MatchExpr m -> translateMatchExpr(m, ctx);
            case ExprAst.CallExpr call -> {
                PortCallInfo pc = matchPortCall(call, ctx.boundRootNames);
                if (pc != null && "Str".equals(pc.portName) && "readingTimeMinutes".equals(pc.opName)) {
                    String fresh = ctx.freshPortCallSymbol("readMins", pc.opSpec.returnType());
                    yield new SmtExpr.Var(fresh, SmtSort.INT);
                }
                if (pc != null && "Hash".equals(pc.portName) && "sha256Hex".equals(pc.opName)) {
                    String fresh = ctx.freshPortCallSymbol("sha256", pc.opSpec.returnType());
                    yield new SmtExpr.Var(fresh, SmtSort.STR);
                }
                if (pc != null && "Auth".equals(pc.portName) && "hashPassword".equals(pc.opName)) {
                    String fresh = ctx.freshPortCallSymbol("pwHash", HirType.STR);
                    SmtExpr len = new SmtExpr.StrLen(new SmtExpr.Var(fresh, SmtSort.STR));
                    ctx.assumptions.add(new SmtExpr.Cmp(">=", len, new SmtExpr.IntLit(32)));
                    ctx.assumptions.add(new SmtExpr.Cmp("<=", len, new SmtExpr.IntLit(255)));
                    yield new SmtExpr.Var(fresh, SmtSort.STR);
                }
                yield null;
            }
            default -> null;
        };
    }

    private SmtExpr translateMatchExpr(ExprAst.MatchExpr m, SymCtx ctx) {
        if (m.arms().size() == 2) {
            // Support `match optField { | Some(v) -> e1 | None -> e2 }` over opt[PrimType]
            HirType scrutType = inferSimpleType(m.scrutinee(), ctx);
            if (scrutType instanceof HirType.OptType opt) {
                ExprAst.MatchArmAst someArm = null;
                ExprAst.MatchArmAst noneArm = null;
                String someVar = null;
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    if (arm.pattern() instanceof PatternAst.VariantPat vp) {
                        if ("Some".equals(vp.name())) {
                            someArm = arm;
                            someVar = vp.bindings().isEmpty() ? null : vp.bindings().get(0);
                        } else if ("None".equals(vp.name())) {
                            noneArm = arm;
                        }
                    }
                }
                if (someArm != null && noneArm != null) {
                    String flag = ctx.freshBoolSymbol("optSome");
                    Sensitivity scrutSens = inferExprSensitivity(m.scrutinee(), ctx);
                    if (someVar != null && !"_".equals(someVar)) {
                        ctx.bindSymbol(someVar, opt.element(), scrutSens);
                    }
                    SmtExpr tExpr = translateExpr(someArm.body(), ctx);
                    SmtExpr eExpr = translateExpr(noneArm.body(), ctx);
                    SmtSort sort = tExpr != null ? inferSmtSort(tExpr) : null;
                    if (tExpr != null && eExpr != null && sort != null) {
                        return new SmtExpr.Ite(new SmtExpr.Var(flag, SmtSort.BOOL), tExpr, eExpr, sort);
                    }
                }
            }
        }
        return null;
    }

    private HirType inferSimpleType(ExprAst expr, SymCtx ctx) {
        if (expr instanceof ExprAst.IdentExpr id) {
            return ctx.nodeTypes.get(id.name());
        }
        if (expr instanceof ExprAst.FieldAccessExpr fa && fa.target() instanceof ExprAst.IdentExpr recId) {
            HirType rt = ctx.nodeTypes.get(recId.name());
            if (rt instanceof HirType.RecordType rec) {
                FieldSpec fs = rec.field(fa.field());
                return fs != null ? fs.type() : null;
            }
        }
        return null;
    }

    private static boolean isScalarLiteral(SmtExpr e) {
        return e instanceof SmtExpr.IntLit || e instanceof SmtExpr.RealLit
                || (e instanceof SmtExpr.Neg n && isScalarLiteral(n.inner()));
    }

    private static SmtSort inferSmtSort(SmtExpr e) {
        return switch (e) {
            case SmtExpr.BoolLit ignored -> SmtSort.BOOL;
            case SmtExpr.IntLit ignored -> SmtSort.INT;
            case SmtExpr.RealLit ignored -> SmtSort.REAL;
            case SmtExpr.StrLit ignored -> SmtSort.STR;
            case SmtExpr.EnumLit el -> new SmtSort.EnumSort(el.enumName(), List.of(el.variant()));
            case SmtExpr.Var v -> v.sort();
            case SmtExpr.Not ignored -> SmtSort.BOOL;
            case SmtExpr.And ignored -> SmtSort.BOOL;
            case SmtExpr.Or ignored -> SmtSort.BOOL;
            case SmtExpr.Cmp ignored -> SmtSort.BOOL;
            case SmtExpr.Ite ite -> ite.sort();
            case SmtExpr.Arith ar -> ar.sort();
            case SmtExpr.Neg neg -> neg.sort();
            case SmtExpr.StrLen ignored -> SmtSort.INT;
            case SmtExpr.NonlinearTerm nl -> nl.sort();
        };
    }

    private static SmtSort toSmtSort(HirType type) {
        return switch (type) {
            case HirType.PrimType p -> switch (p.kind()) {
                case BOOL -> SmtSort.BOOL;
                case INT -> SmtSort.INT;
                case DEC -> SmtSort.REAL;
                case STR, UUID, TIME, DATE -> SmtSort.STR;
                default -> null;
            };
            case HirType.EnumType en -> new SmtSort.EnumSort(en.name(), en.variants());
            default -> null;
        };
    }

    private record PortCallInfo(
            String portName,
            String opName,
            PortOpSpec opSpec,
            HirType schemaTypeArg,
            List<ExprAst> args
    ) {
    }

    private PortCallInfo matchPortCall(ExprAst expr, Set<String> localVars) {
        if (!(expr instanceof ExprAst.CallExpr call)
                || !(call.callee() instanceof ExprAst.FieldAccessExpr fa)
                || !(fa.target() instanceof ExprAst.IdentExpr pId)
                || localVars.contains(pId.name())) {
            return null;
        }
        PortSpec ps = hir.ports().get(pId.name());
        if (ps == null) {
            return null;
        }
        for (PortOpSpec cand : ps.overloads(fa.field())) {
            if (cand.params().size() == call.args().size()) {
                HirType schemaArg = null;
                if (!call.typeArgs().isEmpty() && call.typeArgs().get(0) instanceof dev.rosetta.compiler.ast.TypeSpecAst.RefType rt) {
                    schemaArg = hir.schemas().get(rt.name());
                }
                return new PortCallInfo(pId.name(), fa.field(), cand, schemaArg, call.args());
            }
        }
        return null;
    }

    private static boolean isMutationPortCall(PortCallInfo pc) {
        if ("Db".equals(pc.portName)) {
            return switch (pc.opName) {
                case "insert", "updateOptimistic", "updateBy", "deleteById", "deleteBy", "link", "unlink" -> true;
                default -> false;
            };
        }
        return "Fs".equals(pc.portName) && "writeAtomic".equals(pc.opName);
    }

    private static Sensitivity inferPortReturnSensitivity(PortCallInfo pc) {
        if ("Auth".equals(pc.portName) && ("hashPassword".equals(pc.opName) || "issueToken".equals(pc.opName))) {
            return Sensitivity.SECRET;
        }
        return Sensitivity.NONE;
    }

    private boolean isExprSensitive(ExprAst expr, SymCtx ctx) {
        return SmtObligation.requiresGdprRedaction(inferExprSensitivity(expr, ctx));
    }

    private Sensitivity inferExprSensitivity(ExprAst expr, SymCtx ctx) {
        return switch (expr) {
            case ExprAst.IdentExpr id -> ctx.sensitivities.getOrDefault(id.name(), Sensitivity.NONE);
            case ExprAst.FieldAccessExpr fa -> {
                if (fa.target() instanceof ExprAst.IdentExpr recId) {
                    String sym = recId.name() + "." + fa.field();
                    if (ctx.sensitivities.containsKey(sym)) {
                        yield ctx.sensitivities.get(sym);
                    }
                }
                yield globalFieldSensitivities.getOrDefault(fa.field(), Sensitivity.NONE);
            }
            case ExprAst.ParenExpr p -> inferExprSensitivity(p.inner(), ctx);
            case ExprAst.UnaryExpr u -> inferExprSensitivity(u.operand(), ctx);
            case ExprAst.BinaryExpr b -> maxSens(inferExprSensitivity(b.left(), ctx), inferExprSensitivity(b.right(), ctx));
            default -> Sensitivity.NONE;
        };
    }

    private static Sensitivity maxSens(Sensitivity a, Sensitivity b) {
        return sensRank(a) >= sensRank(b) ? a : b;
    }

    private static int sensRank(Sensitivity s) {
        if (s == null) return 0;
        return switch (s) {
            case NONE -> 0;
            case PSEUDO -> 1;
            case PII -> 2;
            case SENSITIVE -> 3;
            case SECRET -> 4;
        };
    }

    private boolean allFreeVarsBound(ExprAst expr, Set<String> boundRoots) {
        return switch (expr) {
            case ExprAst.LiteralExpr ignored -> true;
            case ExprAst.IdentExpr id -> "None".equals(id.name())
                    || enumVariantToSchema.containsKey(id.name())
                    || boundRoots.contains(id.name());
            case ExprAst.ParenExpr p -> allFreeVarsBound(p.inner(), boundRoots);
            case ExprAst.UnaryExpr u -> allFreeVarsBound(u.operand(), boundRoots);
            case ExprAst.BinaryExpr b -> allFreeVarsBound(b.left(), boundRoots) && allFreeVarsBound(b.right(), boundRoots);
            case ExprAst.FieldAccessExpr fa -> allFreeVarsBound(fa.target(), boundRoots);
            case ExprAst.IfExpr iff -> allFreeVarsBound(iff.cond(), boundRoots)
                    && allFreeVarsBound(iff.thenExpr(), boundRoots)
                    && allFreeVarsBound(iff.elseExpr(), boundRoots);
            default -> true;
        };
    }

    private HirType resolveReturnType(ArtifactDeclAst art, Map<String, HirType> nodeTypes) {
        if (art.returnType() instanceof dev.rosetta.compiler.ast.TypeSpecAst.RefType ref) {
            if ("HttpOut".equals(ref.name())) {
                return HirType.SpecialType.HTTP_OUT;
            }
            HirType s = hir.schemas().get(ref.name());
            if (s != null) {
                return s;
            }
        }
        if (art.returnType() instanceof dev.rosetta.compiler.ast.TypeSpecAst.PrimType p) {
            return HirLowerer.lowerPrimTypePublic(p, art.qualifiedName());
        }
        return nodeTypes.getOrDefault("emit", HirType.ANY);
    }

    private static String nodeIdForEmit() {
        return "emit";
    }

    private final class SymCtx {
        final String artifactName;
        final Map<String, HirType> nodeTypes;
        final Set<String> boundRootNames = new LinkedHashSet<>();
        final Map<String, SmtSort> declarations = new LinkedHashMap<>();
        final Map<String, Sensitivity> sensitivities = new LinkedHashMap<>();
        final List<SmtExpr> assumptions = new ArrayList<>();
        int freshCounter = 0;

        SymCtx(String artifactName, Map<String, HirType> nodeTypes) {
            this.artifactName = artifactName;
            this.nodeTypes = nodeTypes;
        }

        void bindSymbol(String name, HirType type, Sensitivity sens) {
            boundRootNames.add(name);
            if (sens != null && sens != Sensitivity.NONE) {
                sensitivities.put(name, sens);
            }
            if (type instanceof HirType.RecordType rec) {
                for (FieldSpec fs : rec.fields()) {
                    String fSym = name + "." + fs.name();
                    Sensitivity fsSens = fs.sensitivity() != Sensitivity.NONE
                            ? fs.sensitivity()
                            : globalFieldSensitivities.getOrDefault(fs.name(), Sensitivity.NONE);
                    if (fsSens != Sensitivity.NONE) {
                        sensitivities.put(fSym, fsSens);
                    }
                    SmtSort fSort = toSmtSort(fs.type());
                    if (fSort != null) {
                        declarations.put(fSym, fSort);
                        addRefinementAssumptions(fSym, fs.type());
                    }
                }
            } else {
                SmtSort sort = toSmtSort(type);
                if (sort != null) {
                    declarations.put(name, sort);
                    addRefinementAssumptions(name, type);
                }
            }
        }

        String freshBoolSymbol(String prefix) {
            String sym = "$" + prefix + "_" + (++freshCounter);
            declarations.put(sym, SmtSort.BOOL);
            return sym;
        }

        String freshPortCallSymbol(String prefix, HirType type) {
            String sym = "$" + prefix + "_" + (++freshCounter);
            SmtSort sort = toSmtSort(type);
            if (sort != null) {
                declarations.put(sym, sort);
                addRefinementAssumptions(sym, type);
            }
            return sym;
        }

        private void addRefinementAssumptions(String sym, HirType type) {
            if (!(type instanceof HirType.PrimType p) || p.refinement().isEmpty()) {
                return;
            }
            SmtSort sort = declarations.get(sym);
            if (sort == null) {
                return;
            }
            SmtExpr var = new SmtExpr.Var(sym, sort);
            for (NamedGoal ng : buildRefinementGoals(sym, var, p.kind(), p.refinement())) {
                assumptions.add(ng.goal);
            }
            if (p.kind() == PrimKind.UUID) {
                assumptions.add(new SmtExpr.Cmp("==", new SmtExpr.StrLen(var), new SmtExpr.IntLit(36)));
            }
        }

        SmtObligation buildObligation(
                String nodeId,
                ObligationKind kind,
                String desc,
                SmtExpr goal,
                List<String> repairHint
        ) {
            Map<String, Object> slice = new LinkedHashMap<>();
            for (String root : boundRootNames) {
                HirType ht = nodeTypes.get(root);
                if (ht != null && !"result".equals(root)) {
                    slice.put(root, ht.display());
                }
            }
            return new SmtObligation(
                    artifactName,
                    nodeId,
                    kind,
                    desc,
                    declarations,
                    sensitivities,
                    assumptions,
                    goal,
                    slice,
                    repairHint
            );
        }
    }
}
