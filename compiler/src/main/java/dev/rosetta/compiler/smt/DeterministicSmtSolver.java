package dev.rosetta.compiler.smt;

import dev.rosetta.compiler.smt.SmtObligation.ObligationKind;
import dev.rosetta.compiler.smt.SmtObligation.SmtSolverResult;
import dev.rosetta.compiler.smt.SmtObligation.SolverStatus;
import dev.rosetta.runtime.core.Sensitivity;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic compile-time SMT solver over {@code QF_LIA + QF_LRA + Bool + Enum + StrLen}
 * with exact rational arithmetic ({@link Fraction}), integer tightening/branching, finite-domain
 * enum congruence, fail-closed timeout/non-linear guards, GDPR counterexample scrubbing,
 * and optional external SMT-LIB2 solver delegation ({@code z3} / {@code cvc5}).
 */
public final class DeterministicSmtSolver {

    public static final long DEFAULT_TIMEOUT_MS = 250L;
    public static final int DEFAULT_MAX_STEPS = 4_000;

    private final long timeoutMs;
    private final int maxSteps;
    private final String externalSolverBin;

    public DeterministicSmtSolver() {
        this(DEFAULT_TIMEOUT_MS, DEFAULT_MAX_STEPS, resolveConfiguredExternalBin());
    }

    public DeterministicSmtSolver(long timeoutMs, int maxSteps) {
        this(timeoutMs, maxSteps, null);
    }

    public DeterministicSmtSolver(long timeoutMs, int maxSteps, String externalSolverBin) {
        this.timeoutMs = timeoutMs;
        this.maxSteps = maxSteps;
        this.externalSolverBin = externalSolverBin;
    }

    private static String resolveConfiguredExternalBin() {
        String prop = System.getProperty("rosetta.smt.solver.bin");
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv("ROSETTA_SMT_BIN");
        return (env != null && !env.isBlank()) ? env.trim() : null;
    }

    public SmtSolverResult solve(SmtObligation obligation) {
        Objects.requireNonNull(obligation, "obligation");
        if (timeoutMs <= 0 || maxSteps <= 0) {
            return SmtSolverResult.unknown("solver_budget_exhausted");
        }
        if (externalSolverBin != null) {
            SmtSolverResult ext = tryExternalSmtLib2(obligation);
            if (ext != null && ext.status() == SolverStatus.UNSAT) {
                return ext;
            }
        }
        return solveEmbedded(obligation);
    }

    private SmtSolverResult tryExternalSmtLib2(SmtObligation obligation) {
        String script = SmtLib2Emitter.emitSingleObligation(obligation);
        List<String> cmd = externalSolverBin.toLowerCase().contains("cvc5")
                ? List.of(externalSolverBin, "--lang", "smt2")
                : List.of(externalSolverBin, "-in");
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().close();
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return SmtSolverResult.unknown("external_solver_timeout");
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (out.startsWith("unsat")) {
                return SmtSolverResult.unsat();
            }
            return null; // Fall through to embedded solver to extract deterministic scrubbed witness
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    private SmtSolverResult solveEmbedded(SmtObligation ob) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        SolveState state = new SolveState(deadlineNanos, maxSteps, ob.declarations());

        List<SmtExpr> rawConjuncts = new ArrayList<>(ob.assumptions().size() + 2);
        rawConjuncts.addAll(ob.assumptions());
        if (ob.kind() == ObligationKind.GUARD_REACHABILITY) {
            rawConjuncts.add(ob.goal());
        } else {
            rawConjuncts.add(new SmtExpr.Not(ob.goal()));
        }

        // Lift non-boolean ITEs & string lengths into explicit auxiliary variables + axioms
        List<SmtExpr> desugared = new ArrayList<>();
        for (SmtExpr e : rawConjuncts) {
            desugared.add(state.desugarExpr(e));
        }
        desugared.addAll(state.auxiliaryAxioms);

        List<SmtExpr> nnfConjuncts = new ArrayList<>();
        for (SmtExpr e : desugared) {
            flattenAnd(toNnf(e), nnfConjuncts);
        }

        Set<String> goalVars = new LinkedHashSet<>();
        collectVars(ob.goal(), goalVars);

        DpllOutcome outcome = searchDpll(nnfConjuncts, new ArrayList<>(), state);
        return switch (outcome.status) {
            case UNSAT -> SmtSolverResult.unsat();
            case UNKNOWN -> SmtSolverResult.unknown(outcome.reason);
            case SAT -> SmtSolverResult.sat(buildSanitizedWitness(outcome.rawModel, ob, goalVars));
        };
    }

    private record DpllOutcome(SolverStatus status, Map<String, Object> rawModel, String reason) {
    }

    private static DpllOutcome searchDpll(
            List<SmtExpr> pending,
            List<SmtExpr> atoms,
            SolveState state
    ) {
        if (!state.tick()) {
            return new DpllOutcome(SolverStatus.UNKNOWN, Map.of(), "solver_budget_exhausted");
        }
        int idx = 0;
        while (idx < pending.size()) {
            SmtExpr cur = pending.get(idx++);
            if (cur instanceof SmtExpr.BoolLit b) {
                if (!b.value()) {
                    return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
                }
                continue;
            }
            if (cur instanceof SmtExpr.And a) {
                List<SmtExpr> rest = new ArrayList<>(a.args());
                rest.addAll(pending.subList(idx, pending.size()));
                return searchDpll(rest, atoms, state);
            }
            if (cur instanceof SmtExpr.Or o) {
                if (o.args().isEmpty()) {
                    return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
                }
                List<SmtExpr> tail = pending.subList(idx, pending.size());
                boolean sawUnknown = false;
                String unknownReason = null;
                for (SmtExpr branch : o.args()) {
                    List<SmtExpr> nextPending = new ArrayList<>(1 + tail.size());
                    nextPending.add(branch);
                    nextPending.addAll(tail);
                    DpllOutcome brOut = searchDpll(nextPending, new ArrayList<>(atoms), state);
                    if (brOut.status == SolverStatus.SAT) {
                        return brOut;
                    }
                    if (brOut.status == SolverStatus.UNKNOWN) {
                        sawUnknown = true;
                        unknownReason = brOut.reason;
                    }
                }
                return sawUnknown
                        ? new DpllOutcome(SolverStatus.UNKNOWN, Map.of(), unknownReason)
                        : new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
            }
            atoms.add(cur);
        }

        return checkLeafConjunction(atoms, state);
    }

    private static DpllOutcome checkLeafConjunction(List<SmtExpr> atoms, SolveState state) {
        Map<String, Boolean> boolAssign = new LinkedHashMap<>();
        List<SmtExpr.Cmp> enumAndStrCmps = new ArrayList<>();
        List<LinearIneq> arithIneqs = new ArrayList<>();
        boolean sawNonlinear = false;

        for (SmtExpr atom : atoms) {
            if (atom instanceof SmtExpr.Var v && v.sort() instanceof SmtSort.BoolSort) {
                Boolean prev = boolAssign.putIfAbsent(v.name(), true);
                if (prev != null && !prev) {
                    return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
                }
            } else if (atom instanceof SmtExpr.Not(SmtExpr.Var v) && v.sort() instanceof SmtSort.BoolSort) {
                Boolean prev = boolAssign.putIfAbsent(v.name(), false);
                if (prev != null && prev) {
                    return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
                }
            } else if (atom instanceof SmtExpr.Cmp cmp) {
                if (isNumericTerm(cmp.left()) || isNumericTerm(cmp.right())) {
                    LinearParse lp = toLinearDiff(cmp.left(), cmp.right(), state.declarations);
                    if (lp.nonlinear) {
                        sawNonlinear = true;
                    } else {
                        List<LinearIneq> encoded = encodeLinearCmp(cmp.op(), lp.expr, lp.allInt);
                        if (encoded == null) {
                            return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
                        }
                        arithIneqs.addAll(encoded);
                    }
                } else {
                    enumAndStrCmps.add(cmp);
                }
            } else if (atom instanceof SmtExpr.NonlinearTerm) {
                sawNonlinear = true;
            }
        }

        // Check Enum & String equality/disequality theory + propagate string length equalities
        Map<String, Object> discreteModel = new LinkedHashMap<>(boolAssign);
        if (!solveDiscreteEqualities(enumAndStrCmps, state.declarations, arithIneqs, discreteModel)) {
            return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
        }

        // Solve exact rational/integer linear inequalities via Fourier-Motzkin + integer branch-and-bound
        ArithOutcome arithOut = solveLinearArithmetic(arithIneqs, state, 0);
        if (arithOut.status == SolverStatus.UNSAT) {
            return new DpllOutcome(SolverStatus.UNSAT, Map.of(), null);
        }
        if (arithOut.status == SolverStatus.UNKNOWN) {
            return new DpllOutcome(SolverStatus.UNKNOWN, Map.of(), arithOut.reason);
        }
        if (sawNonlinear) {
            // Fail closed: linear relaxation is SAT, but an unverified non-linear constraint was present
            return new DpllOutcome(SolverStatus.UNKNOWN, Map.of(), "nonlinear_arithmetic");
        }

        Map<String, Object> fullModel = new LinkedHashMap<>(discreteModel);
        fullModel.putAll(arithOut.values);
        return new DpllOutcome(SolverStatus.SAT, fullModel, null);
    }

    private static List<SmtExpr> boolToAtoms(Map<String, Boolean> boolAssign) {
        List<SmtExpr> list = new ArrayList<>(boolAssign.size());
        for (Map.Entry<String, Boolean> e : boolAssign.entrySet()) {
            SmtExpr v = new SmtExpr.Var(e.getKey(), SmtSort.BOOL);
            list.add(e.getValue() ? v : new SmtExpr.Not(v));
        }
        return list;
    }

    private static boolean solveDiscreteEqualities(
            List<SmtExpr.Cmp> cmps,
            Map<String, SmtSort> declarations,
            List<LinearIneq> arithIneqs,
            Map<String, Object> outDiscreteModel
    ) {
        Map<String, String> parent = new LinkedHashMap<>();
        Map<String, SmtExpr> termByKey = new LinkedHashMap<>();
        List<String[]> diseqPairs = new ArrayList<>();

        for (SmtExpr.Cmp c : cmps) {
            String lk = discreteKey(c.left(), termByKey, parent);
            String rk = discreteKey(c.right(), termByKey, parent);
            if ("==".equals(c.op())) {
                union(parent, lk, rk);
                // If two string terms are equal, equate their lengths too
                String lenL = strLenVarOrConst(c.left());
                String lenR = strLenVarOrConst(c.right());
                if (lenL != null && lenR != null) {
                    addStrLenEq(lenL, lenR, arithIneqs);
                }
            } else if ("!=".equals(c.op())) {
                diseqPairs.add(new String[]{lk, rk});
            }
        }

        // Group classes and verify literal consistency
        Map<String, List<String>> classes = new LinkedHashMap<>();
        for (String k : parent.keySet()) {
            classes.computeIfAbsent(find(parent, k), ignored -> new ArrayList<>()).add(k);
        }

        Map<String, String> pinnedLiteral = new LinkedHashMap<>();
        Map<String, SmtSort.EnumSort> classEnumSort = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : classes.entrySet()) {
            String root = e.getKey();
            for (String member : e.getValue()) {
                SmtExpr t = termByKey.get(member);
                if (t instanceof SmtExpr.EnumLit el) {
                    String prev = pinnedLiteral.putIfAbsent(root, "E:" + el.variant());
                    if (prev != null && !prev.equals("E:" + el.variant())) {
                        return false;
                    }
                } else if (t instanceof SmtExpr.StrLit sl) {
                    String prev = pinnedLiteral.putIfAbsent(root, "S:" + sl.value());
                    if (prev != null && !prev.equals("S:" + sl.value())) {
                        return false;
                    }
                } else if (t instanceof SmtExpr.Var v && v.sort() instanceof SmtSort.EnumSort es) {
                    classEnumSort.putIfAbsent(root, es);
                }
            }
        }

        for (String[] dq : diseqPairs) {
            if (find(parent, dq[0]).equals(find(parent, dq[1]))) {
                return false;
            }
        }

        // Finite-domain assignment for Enum equivalence classes via backtracking coloring
        List<String> enumRoots = new ArrayList<>(classEnumSort.keySet());
        Map<String, String> chosenEnum = new LinkedHashMap<>();
        for (Map.Entry<String, String> pin : pinnedLiteral.entrySet()) {
            if (pin.getValue().startsWith("E:")) {
                chosenEnum.put(pin.getKey(), pin.getValue().substring(2));
            }
        }
        if (!assignEnums(0, enumRoots, classEnumSort, chosenEnum, diseqPairs, parent, pinnedLiteral)) {
            return false;
        }

        // Check string disequalities between pinned literals
        for (String[] dq : diseqPairs) {
            String r0 = find(parent, dq[0]);
            String r1 = find(parent, dq[1]);
            String p0 = pinnedLiteral.get(r0);
            String p1 = pinnedLiteral.get(r1);
            if (p0 != null && p0.equals(p1)) {
                return false;
            }
        }

        // Populate witness values for Enum & String variables
        int freshStrIdx = 0;
        Map<String, String> assignedStrByRoot = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : classes.entrySet()) {
            String root = e.getKey();
            String enumVal = chosenEnum.get(root);
            String pin = pinnedLiteral.get(root);
            for (String member : e.getValue()) {
                SmtExpr t = termByKey.get(member);
                if (t instanceof SmtExpr.Var v) {
                    if (enumVal != null) {
                        outDiscreteModel.put(v.name(), enumVal);
                    } else if (v.sort() instanceof SmtSort.StrSort) {
                        String sv;
                        if (pin != null && pin.startsWith("S:")) {
                            sv = pin.substring(2);
                        } else {
                            sv = assignedStrByRoot.get(root);
                            if (sv == null) {
                                sv = "s" + (++freshStrIdx);
                                assignedStrByRoot.put(root, sv);
                            }
                        }
                        outDiscreteModel.put(v.name(), sv);
                    }
                }
            }
        }
        return true;
    }

    private static boolean assignEnums(
            int idx,
            List<String> enumRoots,
            Map<String, SmtSort.EnumSort> classEnumSort,
            Map<String, String> chosen,
            List<String[]> diseqPairs,
            Map<String, String> parent,
            Map<String, String> pinnedLiteral
    ) {
        if (idx >= enumRoots.size()) {
            for (String[] dq : diseqPairs) {
                String r0 = find(parent, dq[0]);
                String r1 = find(parent, dq[1]);
                String v0 = chosen.get(r0);
                String v1 = chosen.get(r1);
                if (v0 != null && v0.equals(v1)) {
                    return false;
                }
            }
            return true;
        }
        String root = enumRoots.get(idx);
        if (chosen.containsKey(root)) {
            return assignEnums(idx + 1, enumRoots, classEnumSort, chosen, diseqPairs, parent, pinnedLiteral);
        }
        SmtSort.EnumSort sort = classEnumSort.get(root);
        for (String candidate : sort.variants()) {
            boolean conflict = false;
            for (String[] dq : diseqPairs) {
                String r0 = find(parent, dq[0]);
                String r1 = find(parent, dq[1]);
                if (r0.equals(root) && candidate.equals(chosen.get(r1))) {
                    conflict = true;
                    break;
                }
                if (r1.equals(root) && candidate.equals(chosen.get(r0))) {
                    conflict = true;
                    break;
                }
            }
            if (!conflict) {
                chosen.put(root, candidate);
                if (assignEnums(idx + 1, enumRoots, classEnumSort, chosen, diseqPairs, parent, pinnedLiteral)) {
                    return true;
                }
                chosen.remove(root);
            }
        }
        return false;
    }

    private static String strLenVarOrConst(SmtExpr e) {
        if (e instanceof SmtExpr.Var v && v.sort() instanceof SmtSort.StrSort) {
            return "V:" + SolveState.lenVarName(v.name());
        }
        if (e instanceof SmtExpr.StrLit s && !s.sensitiveRedacted()) {
            return "C:" + s.value().length();
        }
        return null;
    }

    private static void addStrLenEq(String a, String b, List<LinearIneq> out) {
        LinearExpr la = a.startsWith("V:")
                ? LinearExpr.ofVar(a.substring(2))
                : LinearExpr.ofConst(Fraction.of(Long.parseLong(a.substring(2))));
        LinearExpr lb = b.startsWith("V:")
                ? LinearExpr.ofVar(b.substring(2))
                : LinearExpr.ofConst(Fraction.of(Long.parseLong(b.substring(2))));
        LinearExpr diff = la.add(lb.scale(Fraction.MINUS_ONE));
        out.add(new LinearIneq(diff.coeffs, diff.constant.negate(), false));
        LinearExpr neg = diff.scale(Fraction.MINUS_ONE);
        out.add(new LinearIneq(neg.coeffs, neg.constant.negate(), false));
    }

    private static String discreteKey(SmtExpr expr, Map<String, SmtExpr> termByKey, Map<String, String> parent) {
        String key = switch (expr) {
            case SmtExpr.Var v -> "var:" + v.name();
            case SmtExpr.EnumLit el -> "enum:" + el.enumName() + ":" + el.variant();
            case SmtExpr.StrLit sl -> "str:" + sl.value();
            default -> "expr:" + expr.toString();
        };
        termByKey.putIfAbsent(key, expr);
        parent.putIfAbsent(key, key);
        return key;
    }

    private static String find(Map<String, String> parent, String x) {
        String p = parent.get(x);
        if (p == null || p.equals(x)) {
            return x;
        }
        String r = find(parent, p);
        parent.put(x, r);
        return r;
    }

    private static void union(Map<String, String> parent, String a, String b) {
        String ra = find(parent, a);
        String rb = find(parent, b);
        if (!ra.equals(rb)) {
            parent.put(ra, rb);
        }
    }

    private record ArithOutcome(SolverStatus status, Map<String, Object> values, String reason) {
    }

    private record ElimStep(
            String varName,
            boolean intSort,
            List<BoundExpr> lowers,
            List<BoundExpr> uppers
    ) {
    }

    /** Represents {@code sum(coeffs) + constant} as a bound on an eliminated variable. */
    private record BoundExpr(Map<String, Fraction> coeffs, Fraction constant, boolean strict) {
        Fraction eval(Map<String, Fraction> model) {
            Fraction acc = constant;
            for (Map.Entry<String, Fraction> e : coeffs.entrySet()) {
                acc = acc.add(e.getValue().mul(model.getOrDefault(e.getKey(), Fraction.ZERO)));
            }
            return acc;
        }
    }

    /** Represents {@code sum(coeffs[x] * x) <= rhs} (or {@code < rhs} when {@code strict}). */
    private record LinearIneq(Map<String, Fraction> coeffs, Fraction rhs, boolean strict) {
    }

    private static ArithOutcome solveLinearArithmetic(
            List<LinearIneq> initialIneqs,
            SolveState state,
            int branchDepth
    ) {
        if (!state.tick()) {
            return new ArithOutcome(SolverStatus.UNKNOWN, Map.of(), "solver_budget_exhausted");
        }
        if (initialIneqs.isEmpty()) {
            return new ArithOutcome(SolverStatus.SAT, Map.of(), null);
        }

        Set<String> vars = new LinkedHashSet<>();
        for (LinearIneq ineq : initialIneqs) {
            for (Map.Entry<String, Fraction> e : ineq.coeffs.entrySet()) {
                if (!e.getValue().isZero()) {
                    vars.add(e.getKey());
                }
            }
        }

        List<LinearIneq> active = new ArrayList<>(initialIneqs);
        List<ElimStep> steps = new ArrayList<>(vars.size());

        for (String v : vars) {
            if (!state.tick()) {
                return new ArithOutcome(SolverStatus.UNKNOWN, Map.of(), "solver_budget_exhausted");
            }
            List<BoundExpr> lowers = new ArrayList<>();
            List<BoundExpr> uppers = new ArrayList<>();
            List<LinearIneq> untouched = new ArrayList<>();

            for (LinearIneq ineq : active) {
                Fraction c = ineq.coeffs.getOrDefault(v, Fraction.ZERO);
                if (c.isZero()) {
                    untouched.add(ineq);
                } else if (c.signum() > 0) {
                    // c * v + rest <= rhs  ==>  v <= (rhs - rest) / c
                    Map<String, Fraction> map = new LinkedHashMap<>();
                    for (Map.Entry<String, Fraction> e : ineq.coeffs.entrySet()) {
                        if (!e.getKey().equals(v) && !e.getValue().isZero()) {
                            map.put(e.getKey(), e.getValue().negate().div(c));
                        }
                    }
                    uppers.add(new BoundExpr(map, ineq.rhs.div(c), ineq.strict));
                } else {
                    // -d * v + rest <= rhs (d = -c > 0)  ==>  (rest - rhs) / d <= v
                    Fraction d = c.negate();
                    Map<String, Fraction> map = new LinkedHashMap<>();
                    for (Map.Entry<String, Fraction> e : ineq.coeffs.entrySet()) {
                        if (!e.getKey().equals(v) && !e.getValue().isZero()) {
                            map.put(e.getKey(), e.getValue().div(d));
                        }
                    }
                    lowers.add(new BoundExpr(map, ineq.rhs.negate().div(d), ineq.strict));
                }
            }

            boolean isInt = state.isIntVar(v);
            steps.add(new ElimStep(v, isInt, lowers, uppers));

            List<LinearIneq> projected = new ArrayList<>(untouched);
            for (BoundExpr low : lowers) {
                for (BoundExpr up : uppers) {
                    // low <= up  <==>  (low.coeffs - up.coeffs) <= (up.constant - low.constant)
                    Map<String, Fraction> merged = new LinkedHashMap<>(low.coeffs);
                    for (Map.Entry<String, Fraction> ue : up.coeffs.entrySet()) {
                        Fraction next = merged.getOrDefault(ue.getKey(), Fraction.ZERO).sub(ue.getValue());
                        if (next.isZero()) {
                            merged.remove(ue.getKey());
                        } else {
                            merged.put(ue.getKey(), next);
                        }
                    }
                    Fraction nextRhs = up.constant.sub(low.constant);
                    boolean nextStrict = low.strict || up.strict;
                    if (merged.isEmpty()) {
                        int cmp = Fraction.ZERO.compareTo(nextRhs);
                        if (cmp > 0 || (cmp == 0 && nextStrict)) {
                            return new ArithOutcome(SolverStatus.UNSAT, Map.of(), null);
                        }
                    } else {
                        projected.add(new LinearIneq(merged, nextRhs, nextStrict));
                    }
                }
            }
            active = deduplicateIneqs(projected);
        }

        for (LinearIneq rest : active) {
            if (rest.coeffs.isEmpty()) {
                int cmp = Fraction.ZERO.compareTo(rest.rhs);
                if (cmp > 0 || (cmp == 0 && rest.strict)) {
                    return new ArithOutcome(SolverStatus.UNSAT, Map.of(), null);
                }
            }
        }

        // Back-substitute in reverse elimination order to extract canonical witness
        Map<String, Fraction> fracModel = new LinkedHashMap<>();
        for (int i = steps.size() - 1; i >= 0; i--) {
            ElimStep step = steps.get(i);
            Fraction maxLow = null;
            boolean strictLow = false;
            for (BoundExpr low : step.lowers) {
                Fraction val = low.eval(fracModel);
                if (maxLow == null || val.compareTo(maxLow) > 0 || (val.compareTo(maxLow) == 0 && low.strict)) {
                    maxLow = val;
                    strictLow = low.strict;
                }
            }
            Fraction minUp = null;
            boolean strictUp = false;
            for (BoundExpr up : step.uppers) {
                Fraction val = up.eval(fracModel);
                if (minUp == null || val.compareTo(minUp) < 0 || (val.compareTo(minUp) == 0 && up.strict)) {
                    minUp = val;
                    strictUp = up.strict;
                }
            }

            if (step.intSort) {
                BigInteger intLow = maxLow == null ? null : (strictLow ? maxLow.floor().add(BigInteger.ONE) : maxLow.ceil());
                BigInteger intUp = minUp == null ? null : (strictUp ? minUp.ceil().subtract(BigInteger.ONE) : minUp.floor());
                if (intLow != null && intUp != null && intLow.compareTo(intUp) > 0) {
                    if (branchDepth >= 8) {
                        return new ArithOutcome(SolverStatus.UNKNOWN, Map.of(), "integer_branch_limit");
                    }
                    // Branch-and-bound split around fractional maxLow
                    BigInteger floor = maxLow.floor();
                    List<LinearIneq> leftBranch = new ArrayList<>(initialIneqs);
                    leftBranch.add(new LinearIneq(Map.of(step.varName, Fraction.ONE), new Fraction(floor, BigInteger.ONE), false));
                    ArithOutcome leftRes = solveLinearArithmetic(leftBranch, state, branchDepth + 1);
                    if (leftRes.status == SolverStatus.SAT) {
                        return leftRes;
                    }
                    List<LinearIneq> rightBranch = new ArrayList<>(initialIneqs);
                    rightBranch.add(new LinearIneq(Map.of(step.varName, Fraction.MINUS_ONE), new Fraction(floor.add(BigInteger.ONE).negate(), BigInteger.ONE), false));
                    return solveLinearArithmetic(rightBranch, state, branchDepth + 1);
                }
                BigInteger chosen = chooseCanonicalInt(intLow, intUp);
                fracModel.put(step.varName, new Fraction(chosen, BigInteger.ONE));
            } else {
                Fraction chosen = chooseCanonicalReal(maxLow, strictLow, minUp, strictUp);
                fracModel.put(step.varName, chosen);
            }
        }

        Map<String, Object> outValues = new LinkedHashMap<>();
        for (Map.Entry<String, Fraction> e : fracModel.entrySet()) {
            if (state.isIntVar(e.getKey())) {
                BigInteger bi = e.getValue().num;
                outValues.put(e.getKey(), (bi.bitLength() <= 62) ? bi.longValue() : bi);
            } else {
                outValues.put(e.getKey(), e.getValue().toBigDecimal());
            }
        }
        return new ArithOutcome(SolverStatus.SAT, outValues, null);
    }

    private static List<LinearIneq> deduplicateIneqs(List<LinearIneq> ineqs) {
        if (ineqs.size() <= 1) {
            return ineqs;
        }
        Map<Map<String, Fraction>, LinearIneq> best = new LinkedHashMap<>();
        for (LinearIneq cur : ineqs) {
            LinearIneq prev = best.get(cur.coeffs);
            if (prev == null) {
                best.put(cur.coeffs, cur);
            } else {
                int cmp = cur.rhs.compareTo(prev.rhs);
                if (cmp < 0 || (cmp == 0 && cur.strict && !prev.strict)) {
                    best.put(cur.coeffs, cur);
                }
            }
        }
        return new ArrayList<>(best.values());
    }

    private static BigInteger chooseCanonicalInt(BigInteger low, BigInteger up) {
        if (low == null && up == null) {
            return BigInteger.ZERO;
        }
        if (low != null && up != null) {
            if (low.signum() <= 0 && up.signum() >= 0) {
                return BigInteger.ZERO;
            }
            return low.signum() > 0 ? low : up;
        }
        if (low != null) {
            return low.signum() <= 0 ? BigInteger.ZERO : low;
        }
        return up.signum() >= 0 ? BigInteger.ZERO : up;
    }

    private static Fraction chooseCanonicalReal(Fraction low, boolean strictLow, Fraction up, boolean strictUp) {
        if (low == null && up == null) {
            return Fraction.ZERO;
        }
        if (low != null && up != null) {
            boolean zeroAboveLow = strictLow ? Fraction.ZERO.compareTo(low) > 0 : Fraction.ZERO.compareTo(low) >= 0;
            boolean zeroBelowUp = strictUp ? Fraction.ZERO.compareTo(up) < 0 : Fraction.ZERO.compareTo(up) <= 0;
            if (zeroAboveLow && zeroBelowUp) {
                return Fraction.ZERO;
            }
            if (!strictLow && !strictUp && low.equals(up)) {
                return low;
            }
            return low.add(up).div(Fraction.of(2));
        }
        if (low != null) {
            boolean zeroOk = strictLow ? Fraction.ZERO.compareTo(low) > 0 : Fraction.ZERO.compareTo(low) >= 0;
            if (zeroOk) {
                return Fraction.ZERO;
            }
            return strictLow ? low.add(Fraction.ONE) : low;
        }
        boolean zeroOk = strictUp ? Fraction.ZERO.compareTo(up) < 0 : Fraction.ZERO.compareTo(up) <= 0;
        if (zeroOk) {
            return Fraction.ZERO;
        }
        return strictUp ? up.sub(Fraction.ONE) : up;
    }

    private static Map<String, Object> buildSanitizedWitness(
            Map<String, Object> rawModel,
            SmtObligation ob,
            Set<String> goalVars
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        // Prioritize variables appearing directly in the violated goal
        List<String> orderedKeys = new ArrayList<>();
        for (String gv : goalVars) {
            if (!gv.startsWith("$")) {
                orderedKeys.add(gv);
            }
        }
        if (orderedKeys.isEmpty()) {
            for (String k : ob.declarations().keySet()) {
                if (!k.startsWith("$") && !orderedKeys.contains(k)) {
                    orderedKeys.add(k);
                }
            }
        }

        for (String key : orderedKeys) {
            Sensitivity sens = ob.sensitivities().getOrDefault(key, Sensitivity.NONE);
            if (SmtObligation.requiresGdprRedaction(sens)) {
                out.put(key, SmtObligation.redactPlaceholder(sens));
                continue;
            }
            SmtSort sort = ob.declarations().get(key);
            if (sort instanceof SmtSort.StrSort) {
                Object lenObj = rawModel.get(SolveState.lenVarName(key));
                Object strObj = rawModel.get(key);
                if (lenObj instanceof Number n) {
                    int targetLen = Math.max(0, Math.min(16, n.intValue()));
                    out.put(key, "a".repeat(targetLen));
                } else if (strObj != null) {
                    out.put(key, strObj);
                }
            } else if (rawModel.containsKey(key)) {
                out.put(key, rawModel.get(key));
            }
        }
        return out;
    }

    private static SmtExpr toNnf(SmtExpr expr) {
        return switch (expr) {
            case SmtExpr.BoolLit b -> b;
            case SmtExpr.Var v -> v;
            case SmtExpr.And a -> new SmtExpr.And(a.args().stream().map(DeterministicSmtSolver::toNnf).toList());
            case SmtExpr.Or o -> new SmtExpr.Or(o.args().stream().map(DeterministicSmtSolver::toNnf).toList());
            case SmtExpr.Ite ite -> toNnf(new SmtExpr.Or(List.of(
                    new SmtExpr.And(List.of(ite.cond(), ite.thenBranch())),
                    new SmtExpr.And(List.of(new SmtExpr.Not(ite.cond()), ite.elseBranch()))
            )));
            case SmtExpr.Cmp cmp -> {
                if (isBoolSort(cmp.left()) || isBoolSort(cmp.right())) {
                    if ("==".equals(cmp.op())) {
                        yield toNnf(new SmtExpr.Or(List.of(
                                new SmtExpr.And(List.of(cmp.left(), cmp.right())),
                                new SmtExpr.And(List.of(new SmtExpr.Not(cmp.left()), new SmtExpr.Not(cmp.right())))
                        )));
                    }
                    if ("!=".equals(cmp.op())) {
                        yield toNnf(new SmtExpr.Or(List.of(
                                new SmtExpr.And(List.of(cmp.left(), new SmtExpr.Not(cmp.right()))),
                                new SmtExpr.And(List.of(new SmtExpr.Not(cmp.left()), cmp.right()))
                        )));
                    }
                }
                if ("!=".equals(cmp.op()) && (isNumericTerm(cmp.left()) || isNumericTerm(cmp.right()))) {
                    yield new SmtExpr.Or(List.of(
                            new SmtExpr.Cmp("<", cmp.left(), cmp.right()),
                            new SmtExpr.Cmp(">", cmp.left(), cmp.right())
                    ));
                }
                yield cmp;
            }
            case SmtExpr.Not n -> pushNot(n.inner());
            default -> expr;
        };
    }

    private static SmtExpr pushNot(SmtExpr inner) {
        return switch (inner) {
            case SmtExpr.BoolLit b -> new SmtExpr.BoolLit(!b.value());
            case SmtExpr.Not nn -> toNnf(nn.inner());
            case SmtExpr.And a -> new SmtExpr.Or(a.args().stream().map(x -> toNnf(new SmtExpr.Not(x))).toList());
            case SmtExpr.Or o -> new SmtExpr.And(o.args().stream().map(x -> toNnf(new SmtExpr.Not(x))).toList());
            case SmtExpr.Ite ite -> toNnf(new SmtExpr.Or(List.of(
                    new SmtExpr.And(List.of(ite.cond(), new SmtExpr.Not(ite.thenBranch()))),
                    new SmtExpr.And(List.of(new SmtExpr.Not(ite.cond()), new SmtExpr.Not(ite.elseBranch())))
            )));
            case SmtExpr.Cmp cmp -> {
                String inv = switch (cmp.op()) {
                    case "==" -> "!=";
                    case "!=" -> "==";
                    case "<" -> ">=";
                    case "<=" -> ">";
                    case ">" -> "<=";
                    case ">=" -> "<";
                    default -> cmp.op();
                };
                yield toNnf(new SmtExpr.Cmp(inv, cmp.left(), cmp.right()));
            }
            default -> new SmtExpr.Not(inner);
        };
    }

    private static void flattenAnd(SmtExpr expr, List<SmtExpr> out) {
        if (expr instanceof SmtExpr.And a) {
            for (SmtExpr item : a.args()) {
                flattenAnd(item, out);
            }
        } else {
            out.add(expr);
        }
    }

    private static void collectVars(SmtExpr expr, Set<String> out) {
        switch (expr) {
            case SmtExpr.Var v -> out.add(v.name());
            case SmtExpr.Not n -> collectVars(n.inner(), out);
            case SmtExpr.And a -> a.args().forEach(x -> collectVars(x, out));
            case SmtExpr.Or o -> o.args().forEach(x -> collectVars(x, out));
            case SmtExpr.Ite ite -> {
                collectVars(ite.cond(), out);
                collectVars(ite.thenBranch(), out);
                collectVars(ite.elseBranch(), out);
            }
            case SmtExpr.Cmp c -> {
                collectVars(c.left(), out);
                collectVars(c.right(), out);
            }
            case SmtExpr.Arith ar -> {
                collectVars(ar.left(), out);
                collectVars(ar.right(), out);
            }
            case SmtExpr.Neg neg -> collectVars(neg.inner(), out);
            case SmtExpr.StrLen sl -> collectVars(sl.strExpr(), out);
            default -> {
            }
        }
    }

    private static boolean isBoolSort(SmtExpr e) {
        return e instanceof SmtExpr.BoolLit
                || (e instanceof SmtExpr.Var v && v.sort() instanceof SmtSort.BoolSort)
                || e instanceof SmtExpr.Not
                || e instanceof SmtExpr.And
                || e instanceof SmtExpr.Or
                || e instanceof SmtExpr.Cmp;
    }

    private static boolean isNumericTerm(SmtExpr e) {
        return switch (e) {
            case SmtExpr.IntLit ignored -> true;
            case SmtExpr.RealLit ignored -> true;
            case SmtExpr.Arith ignored -> true;
            case SmtExpr.Neg ignored -> true;
            case SmtExpr.StrLen ignored -> true;
            case SmtExpr.Var v -> v.sort() instanceof SmtSort.IntSort || v.sort() instanceof SmtSort.RealSort;
            case SmtExpr.NonlinearTerm nl -> nl.sort() instanceof SmtSort.IntSort || nl.sort() instanceof SmtSort.RealSort;
            default -> false;
        };
    }

    private record LinearParse(LinearExpr expr, boolean allInt, boolean nonlinear) {
    }

    private static LinearParse toLinearDiff(SmtExpr left, SmtExpr right, Map<String, SmtSort> decls) {
        LinearParse l = toLinear(left, decls);
        LinearParse r = toLinear(right, decls);
        if (l.nonlinear || r.nonlinear) {
            return new LinearParse(LinearExpr.ofConst(Fraction.ZERO), false, true);
        }
        LinearExpr diff = l.expr.add(r.expr.scale(Fraction.MINUS_ONE));
        boolean allInt = l.allInt && r.allInt && diff.hasIntegerCoefficients();
        return new LinearParse(diff, allInt, false);
    }

    private static LinearParse toLinear(SmtExpr expr, Map<String, SmtSort> decls) {
        return switch (expr) {
            case SmtExpr.IntLit i -> new LinearParse(LinearExpr.ofConst(Fraction.of(i.value())), true, false);
            case SmtExpr.RealLit r -> new LinearParse(LinearExpr.ofConst(Fraction.fromBigDecimal(r.value())), false, false);
            case SmtExpr.Var v -> {
                boolean isInt = decls.getOrDefault(v.name(), v.sort()) instanceof SmtSort.IntSort;
                yield new LinearParse(LinearExpr.ofVar(v.name()), isInt, false);
            }
            case SmtExpr.Neg neg -> {
                LinearParse inner = toLinear(neg.inner(), decls);
                yield inner.nonlinear ? inner : new LinearParse(inner.expr.scale(Fraction.MINUS_ONE), inner.allInt, false);
            }
            case SmtExpr.Arith ar -> {
                LinearParse l = toLinear(ar.left(), decls);
                LinearParse r = toLinear(ar.right(), decls);
                if (l.nonlinear || r.nonlinear) {
                    yield new LinearParse(LinearExpr.ofConst(Fraction.ZERO), false, true);
                }
                yield switch (ar.op()) {
                    case "+" -> new LinearParse(l.expr.add(r.expr), l.allInt && r.allInt, false);
                    case "-" -> new LinearParse(l.expr.add(r.expr.scale(Fraction.MINUS_ONE)), l.allInt && r.allInt, false);
                    case "*" -> {
                        if (l.expr.coeffs.isEmpty()) {
                            yield new LinearParse(r.expr.scale(l.expr.constant), l.allInt && r.allInt, false);
                        }
                        if (r.expr.coeffs.isEmpty()) {
                            yield new LinearParse(l.expr.scale(r.expr.constant), l.allInt && r.allInt, false);
                        }
                        yield new LinearParse(LinearExpr.ofConst(Fraction.ZERO), false, true);
                    }
                    default -> new LinearParse(LinearExpr.ofConst(Fraction.ZERO), false, true);
                };
            }
            default -> new LinearParse(LinearExpr.ofConst(Fraction.ZERO), false, true);
        };
    }

    /**
     * Encodes {@code diff <op> 0} into {@code sum(coeffs) <= rhs}. Returns {@code null} if trivially UNSAT.
     */
    private static List<LinearIneq> encodeLinearCmp(String op, LinearExpr diff, boolean allInt) {
        if (diff.coeffs.isEmpty()) {
            int s = diff.constant.signum();
            boolean ok = switch (op) {
                case "==" -> s == 0;
                case "<" -> s < 0;
                case "<=" -> s <= 0;
                case ">" -> s > 0;
                case ">=" -> s >= 0;
                default -> false;
            };
            return ok ? List.of() : null;
        }
        return switch (op) {
            case "<=" -> List.of(new LinearIneq(diff.coeffs, diff.constant.negate(), false));
            case "<" -> allInt
                    ? List.of(new LinearIneq(diff.coeffs, diff.constant.negate().sub(Fraction.ONE), false))
                    : List.of(new LinearIneq(diff.coeffs, diff.constant.negate(), true));
            case ">=" -> {
                LinearExpr neg = diff.scale(Fraction.MINUS_ONE);
                yield List.of(new LinearIneq(neg.coeffs, neg.constant.negate(), false));
            }
            case ">" -> {
                LinearExpr neg = diff.scale(Fraction.MINUS_ONE);
                yield allInt
                        ? List.of(new LinearIneq(neg.coeffs, neg.constant.negate().sub(Fraction.ONE), false))
                        : List.of(new LinearIneq(neg.coeffs, neg.constant.negate(), true));
            }
            case "==" -> {
                LinearExpr neg = diff.scale(Fraction.MINUS_ONE);
                yield List.of(
                        new LinearIneq(diff.coeffs, diff.constant.negate(), false),
                        new LinearIneq(neg.coeffs, neg.constant.negate(), false)
                );
            }
            default -> List.of();
        };
    }

    private static final class SolveState {
        final long deadlineNanos;
        final int maxSteps;
        final Map<String, SmtSort> declarations;
        final List<SmtExpr> auxiliaryAxioms = new ArrayList<>();
        int steps = 0;
        int iteSeq = 0;

        SolveState(long deadlineNanos, int maxSteps, Map<String, SmtSort> baseDecls) {
            this.deadlineNanos = deadlineNanos;
            this.maxSteps = maxSteps;
            this.declarations = new LinkedHashMap<>(baseDecls);
        }

        boolean tick() {
            steps++;
            return steps <= maxSteps && System.nanoTime() <= deadlineNanos;
        }

        boolean isIntVar(String name) {
            return declarations.get(name) instanceof SmtSort.IntSort;
        }

        static String lenVarName(String strVarName) {
            return "$len$" + strVarName;
        }

        SmtExpr desugarExpr(SmtExpr expr) {
            return switch (expr) {
                case SmtExpr.Not n -> new SmtExpr.Not(desugarExpr(n.inner()));
                case SmtExpr.And a -> new SmtExpr.And(a.args().stream().map(this::desugarExpr).toList());
                case SmtExpr.Or o -> new SmtExpr.Or(o.args().stream().map(this::desugarExpr).toList());
                case SmtExpr.Ite ite -> {
                    SmtExpr dc = desugarExpr(ite.cond());
                    SmtExpr dt = desugarExpr(ite.thenBranch());
                    SmtExpr de = desugarExpr(ite.elseBranch());
                    if (ite.sort() instanceof SmtSort.BoolSort) {
                        yield new SmtExpr.Ite(dc, dt, de, SmtSort.BOOL);
                    }
                    String fresh = "$ite$" + (++iteSeq);
                    declarations.put(fresh, ite.sort());
                    SmtExpr fv = new SmtExpr.Var(fresh, ite.sort());
                    auxiliaryAxioms.add(new SmtExpr.Or(List.of(
                            new SmtExpr.And(List.of(dc, new SmtExpr.Cmp("==", fv, dt))),
                            new SmtExpr.And(List.of(new SmtExpr.Not(dc), new SmtExpr.Cmp("==", fv, de)))
                    )));
                    yield fv;
                }
                case SmtExpr.Cmp c -> new SmtExpr.Cmp(c.op(), desugarExpr(c.left()), desugarExpr(c.right()));
                case SmtExpr.Arith ar -> new SmtExpr.Arith(ar.op(), desugarExpr(ar.left()), desugarExpr(ar.right()), ar.sort());
                case SmtExpr.Neg neg -> new SmtExpr.Neg(desugarExpr(neg.inner()), neg.sort());
                case SmtExpr.StrLen sl -> {
                    SmtExpr inner = desugarExpr(sl.strExpr());
                    if (inner instanceof SmtExpr.StrLit lit) {
                        yield lit.sensitiveRedacted()
                                ? ensureLenVar("$redacted_str$" + (++iteSeq))
                                : new SmtExpr.IntLit(lit.value().length());
                    }
                    if (inner instanceof SmtExpr.Var v) {
                        yield ensureLenVar(v.name());
                    }
                    yield ensureLenVar("$str_expr$" + (++iteSeq));
                }
                default -> expr;
            };
        }

        private SmtExpr.Var ensureLenVar(String strName) {
            String lv = lenVarName(strName);
            if (!declarations.containsKey(lv)) {
                declarations.put(lv, SmtSort.INT);
                auxiliaryAxioms.add(new SmtExpr.Cmp(">=", new SmtExpr.Var(lv, SmtSort.INT), new SmtExpr.IntLit(0)));
            }
            return new SmtExpr.Var(lv, SmtSort.INT);
        }
    }

    private record LinearExpr(Map<String, Fraction> coeffs, Fraction constant) {
        static LinearExpr ofConst(Fraction c) {
            return new LinearExpr(Map.of(), c);
        }

        static LinearExpr ofVar(String name) {
            return new LinearExpr(Map.of(name, Fraction.ONE), Fraction.ZERO);
        }

        LinearExpr add(LinearExpr other) {
            Map<String, Fraction> m = new LinkedHashMap<>(coeffs);
            for (Map.Entry<String, Fraction> e : other.coeffs.entrySet()) {
                Fraction next = m.getOrDefault(e.getKey(), Fraction.ZERO).add(e.getValue());
                if (next.isZero()) {
                    m.remove(e.getKey());
                } else {
                    m.put(e.getKey(), next);
                }
            }
            return new LinearExpr(Collections.unmodifiableMap(m), constant.add(other.constant));
        }

        LinearExpr scale(Fraction factor) {
            if (factor.isZero()) {
                return ofConst(Fraction.ZERO);
            }
            Map<String, Fraction> m = new LinkedHashMap<>(coeffs.size());
            for (Map.Entry<String, Fraction> e : coeffs.entrySet()) {
                m.put(e.getKey(), e.getValue().mul(factor));
            }
            return new LinearExpr(Collections.unmodifiableMap(m), constant.mul(factor));
        }

        boolean hasIntegerCoefficients() {
            if (!constant.den.equals(BigInteger.ONE)) {
                return false;
            }
            for (Fraction f : coeffs.values()) {
                if (!f.den.equals(BigInteger.ONE)) {
                    return false;
                }
            }
            return true;
        }
    }

    static final class Fraction implements Comparable<Fraction> {
        static final Fraction ZERO = new Fraction(BigInteger.ZERO, BigInteger.ONE);
        static final Fraction ONE = new Fraction(BigInteger.ONE, BigInteger.ONE);
        static final Fraction MINUS_ONE = new Fraction(BigInteger.ONE.negate(), BigInteger.ONE);

        final BigInteger num;
        final BigInteger den;

        Fraction(BigInteger num, BigInteger den) {
            if (den.signum() == 0) {
                throw new ArithmeticException("Zero denominator");
            }
            if (den.signum() < 0) {
                num = num.negate();
                den = den.negate();
            }
            BigInteger g = num.gcd(den);
            this.num = g.equals(BigInteger.ONE) ? num : num.divide(g);
            this.den = g.equals(BigInteger.ONE) ? den : den.divide(g);
        }

        static Fraction of(long v) {
            return new Fraction(BigInteger.valueOf(v), BigInteger.ONE);
        }

        static Fraction fromBigDecimal(BigDecimal bd) {
            BigDecimal stripped = bd.stripTrailingZeros();
            int scale = stripped.scale();
            if (scale <= 0) {
                return new Fraction(stripped.toBigIntegerExact(), BigInteger.ONE);
            }
            return new Fraction(stripped.unscaledValue(), BigInteger.TEN.pow(scale));
        }

        boolean isZero() {
            return num.signum() == 0;
        }

        int signum() {
            return num.signum();
        }

        Fraction negate() {
            return new Fraction(num.negate(), den);
        }

        Fraction add(Fraction o) {
            return new Fraction(num.multiply(o.den).add(o.num.multiply(den)), den.multiply(o.den));
        }

        Fraction sub(Fraction o) {
            return new Fraction(num.multiply(o.den).subtract(o.num.multiply(den)), den.multiply(o.den));
        }

        Fraction mul(Fraction o) {
            return new Fraction(num.multiply(o.num), den.multiply(o.den));
        }

        Fraction div(Fraction o) {
            return new Fraction(num.multiply(o.den), den.multiply(o.num));
        }

        BigInteger floor() {
            BigInteger[] qr = num.divideAndRemainder(den);
            if (qr[1].signum() < 0) {
                return qr[0].subtract(BigInteger.ONE);
            }
            return qr[0];
        }

        BigInteger ceil() {
            BigInteger[] qr = num.divideAndRemainder(den);
            if (qr[1].signum() > 0) {
                return qr[0].add(BigInteger.ONE);
            }
            return qr[0];
        }

        BigDecimal toBigDecimal() {
            if (den.equals(BigInteger.ONE)) {
                return new BigDecimal(num);
            }
            return new BigDecimal(num).divide(new BigDecimal(den), 4, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
        }

        @Override
        public int compareTo(Fraction o) {
            return num.multiply(o.den).compareTo(o.num.multiply(den));
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof Fraction f && num.equals(f.num) && den.equals(f.den);
        }

        @Override
        public int hashCode() {
            return Objects.hash(num, den);
        }
    }
}
