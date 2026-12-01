package dev.rosetta.compiler.smt;

import dev.rosetta.runtime.core.Sensitivity;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Self-contained compile-time SMT verification obligation with GDPR sensitivity metadata.
 */
public record SmtObligation(
        String artifactName,
        String nodeId,
        ObligationKind kind,
        String description,
        Map<String, SmtSort> declarations,
        Map<String, Sensitivity> sensitivities,
        List<SmtExpr> assumptions,
        SmtExpr goal,
        Map<String, Object> causalSlice,
        List<String> repairHint
) {

    public enum ObligationKind {
        /** Prove {@code assumptions |= goal} (check {@code SAT(assumptions /\ !goal) == UNSAT}). */
        REFINEMENT,
        /** Prove {@code assumptions |= goal} for state-machine / domain {@code inv}. */
        INVARIANT,
        /** Prove {@code assumptions |= goal} for artifact {@code ens}. */
        POSTCONDITION,
        /** Prove guard condition is reachable ({@code SAT(assumptions /\ goal) == SAT}). */
        GUARD_REACHABILITY
    }

    public enum SolverStatus {
        UNSAT,
        SAT,
        UNKNOWN
    }

    public record SmtSolverResult(
            SolverStatus status,
            Map<String, Object> sanitizedModel,
            String reason
    ) {
        public SmtSolverResult {
            Objects.requireNonNull(status, "status");
            sanitizedModel = sanitizedModel == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sanitizedModel));
        }

        public static SmtSolverResult unsat() {
            return new SmtSolverResult(SolverStatus.UNSAT, Map.of(), null);
        }

        public static SmtSolverResult sat(Map<String, Object> sanitizedModel) {
            return new SmtSolverResult(SolverStatus.SAT, sanitizedModel, null);
        }

        public static SmtSolverResult unknown(String reason) {
            return new SmtSolverResult(SolverStatus.UNKNOWN, Map.of(), reason == null ? "timeout_or_nonlinear" : reason);
        }
    }

    public SmtObligation {
        Objects.requireNonNull(artifactName, "artifactName");
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(description, "description");
        declarations = Collections.unmodifiableMap(new LinkedHashMap<>(declarations));
        sensitivities = sensitivities == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sensitivities));
        assumptions = List.copyOf(assumptions);
        Objects.requireNonNull(goal, "goal");
        causalSlice = causalSlice == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(causalSlice));
        repairHint = repairHint == null ? List.of() : List.copyOf(repairHint);
    }

    public static String redactPlaceholder(Sensitivity s) {
        if (s == null) {
            return "<REDACTED>";
        }
        return switch (s) {
            case SECRET -> "<REDACTED:SECRET>";
            case SENSITIVE -> "<REDACTED:SENSITIVE>";
            case PII -> "<REDACTED:PII>";
            case PSEUDO -> "<REDACTED:PSEUDO>";
            case NONE -> "";
        };
    }

    public static boolean requiresGdprRedaction(Sensitivity s) {
        return s == Sensitivity.PII || s == Sensitivity.SENSITIVE || s == Sensitivity.SECRET;
    }
}
