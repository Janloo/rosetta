package dev.rosetta.compiler.diag;

import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;

import java.util.List;
import java.util.Objects;

/**
 * Compile-time exception carrying compact {@link UnifiedDiagnosticEnvelope}s
 * with zero human-oriented prose or stack-trace noise.
 */
public final class RosettaCompileException extends RuntimeException {

    private final List<UnifiedDiagnosticEnvelope> diagnostics;

    public RosettaCompileException(UnifiedDiagnosticEnvelope diagnostic) {
        this(List.of(Objects.requireNonNull(diagnostic, "diagnostic")));
    }

    public RosettaCompileException(List<UnifiedDiagnosticEnvelope> diagnostics) {
        super(formatSummary(diagnostics), null, false, false);
        if (diagnostics == null || diagnostics.isEmpty()) {
            throw new IllegalArgumentException("diagnostics must not be empty");
        }
        this.diagnostics = List.copyOf(diagnostics);
    }

    public List<UnifiedDiagnosticEnvelope> diagnostics() {
        return diagnostics;
    }

    public UnifiedDiagnosticEnvelope primaryDiagnostic() {
        return diagnostics.get(0);
    }

    private static String formatSummary(List<UnifiedDiagnosticEnvelope> diags) {
        if (diags == null || diags.isEmpty()) {
            return "Rosetta compilation failed";
        }
        return diags.get(0).toJsonLine();
    }
}
