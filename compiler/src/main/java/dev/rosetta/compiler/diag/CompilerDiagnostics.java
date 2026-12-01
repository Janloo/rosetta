package dev.rosetta.compiler.diag;

import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Factory for compact single-line {@link UnifiedDiagnosticEnvelope}s (~40-100 tokens, <= 350 bytes)
 * across compile-time stages ({@code PARSE}, {@code TYPE}, {@code EFFECT}, {@code SMT}).
 */
public final class CompilerDiagnostics {

    private CompilerDiagnostics() {
    }

    public static UnifiedDiagnosticEnvelope parseError(
            String moduleOrSource,
            int line,
            int col,
            String expected,
            String actual
    ) {
        String safeOrigin = (moduleOrSource == null || moduleOrSource.isBlank() ? "module" : moduleOrSource)
                + "#L" + line;
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("line", line);
        cause.put("col", col);
        cause.put("got", truncate(actual, 24));
        return new UnifiedDiagnosticEnvelope(
                "PARSE",
                "CONTRACT",
                safeOrigin,
                cause,
                Map.of(),
                List.of(truncate(expected, 32), truncate(actual, 24)),
                null,
                List.of("fix_syntax", "L" + line + ":C" + col)
        );
    }

    public static UnifiedDiagnosticEnvelope dagCycle(
            String artifactName,
            String originNode,
            List<String> cyclePath,
            Map<String, Object> slice
    ) {
        return new UnifiedDiagnosticEnvelope(
                "TYPE",
                "DAG_CYCLE",
                artifactName + "#" + originNode,
                Map.of("cycle", cyclePath),
                trimSlice(slice),
                List.of("acyclic_dag", String.join("->", cyclePath)),
                null,
                List.of("break_cycle", originNode)
        );
    }

    public static UnifiedDiagnosticEnvelope capabilityDenied(
            String artifactName,
            String nodeId,
            String undeclaredPort,
            String opName,
            List<String> declaredCaps,
            Map<String, Object> slice
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("port", undeclaredPort);
        cause.put("op", opName);
        cause.put("caps", declaredCaps);
        return new UnifiedDiagnosticEnvelope(
                "EFFECT",
                "CAPABILITY_DENIED",
                artifactName + "#" + nodeId,
                cause,
                trimSlice(slice),
                List.of("declared:" + undeclaredPort, "missing:" + undeclaredPort),
                null,
                List.of("add_cap", artifactName, undeclaredPort)
        );
    }

    public static UnifiedDiagnosticEnvelope unhandledErrorVariant(
            String artifactName,
            String nodeId,
            String targetOp,
            List<String> missingVariants,
            Map<String, Object> slice
    ) {
        String firstMissing = missingVariants.isEmpty() ? "Err" : missingVariants.get(0);
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("op", targetOp);
        cause.put("missing", missingVariants);
        return new UnifiedDiagnosticEnvelope(
                "EFFECT",
                "UNHANDLED_ERROR_VARIANT",
                artifactName + "#" + nodeId,
                cause,
                trimSlice(slice),
                List.of("exhaustive_arms", "missing:" + String.join("|", missingVariants)),
                null,
                List.of("wire_error", nodeId, firstMissing)
        );
    }

    public static UnifiedDiagnosticEnvelope urlSensitiveField(
            String artifactName,
            String nodeId,
            String fieldName,
            String sensitivityTag,
            String urlSource
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("field", fieldName);
        cause.put("tag", sensitivityTag);
        cause.put("in", urlSource);
        return new UnifiedDiagnosticEnvelope(
                "TYPE",
                "URL_SENSITIVE_FIELD",
                artifactName + "#" + nodeId,
                cause,
                Map.of(),
                List.of("body_only", urlSource + ":" + fieldName),
                null,
                List.of("move_to_body", fieldName)
        );
    }

    public static UnifiedDiagnosticEnvelope sensitiveErrorLeak(
            String ownerName,
            String nodeId,
            String sensitivityTag
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("op", "Http.fail");
        cause.put("tag", sensitivityTag);
        return new UnifiedDiagnosticEnvelope(
                "EFFECT",
                "SENSITIVE_ERROR_LEAK",
                ownerName + "#" + nodeId,
                cause,
                Map.of(),
                List.of("sensitivity:NONE", "sensitivity:" + sensitivityTag),
                null,
                List.of("scrub_error_payload", nodeId)
        );
    }

    public static UnifiedDiagnosticEnvelope staticRefinementViolation(
            String artifactName,
            String nodeId,
            String fieldPath,
            String constraintDesc,
            Object actualValue,
            Map<String, Object> slice
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("field", fieldPath);
        cause.put("pred", truncate(constraintDesc, 32));
        cause.put("val", actualValue);
        return new UnifiedDiagnosticEnvelope(
                "SMT",
                "INVARIANT",
                artifactName + "#" + nodeId,
                cause,
                trimSlice(slice),
                List.of(truncate(constraintDesc, 32), String.valueOf(actualValue)),
                null,
                List.of("replace_node", nodeId, fieldPath)
        );
    }

    public static UnifiedDiagnosticEnvelope smtViolation(
            String code,
            String artifactName,
            String nodeId,
            String vcDescription,
            Map<String, Object> sanitizedCounterexample,
            Map<String, Object> slice,
            List<String> fixHint
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("vc", truncate(vcDescription, 36));
        if (sanitizedCounterexample != null && !sanitizedCounterexample.isEmpty()) {
            cause.put("cex", trimCounterexample(sanitizedCounterexample));
        }
        String cexSummary = (sanitizedCounterexample == null || sanitizedCounterexample.isEmpty())
                ? "unproved"
                : formatCompactCex(sanitizedCounterexample);
        Map<String, Object> compactSlice = new LinkedHashMap<>();
        if (slice != null) {
            int n = 0;
            for (Map.Entry<String, Object> e : slice.entrySet()) {
                if (n++ >= 2) break;
                compactSlice.put(e.getKey(), e.getValue());
            }
        }
        return new UnifiedDiagnosticEnvelope(
                "SMT",
                code == null || code.isBlank() ? "INVARIANT" : code,
                artifactName + "#" + nodeId,
                cause,
                compactSlice,
                List.of(truncate(vcDescription, 22), truncate(cexSummary, 24)),
                null,
                fixHint == null || fixHint.isEmpty() ? List.of("set_guard", artifactName, nodeId) : fixHint
        );
    }

    public static UnifiedDiagnosticEnvelope smtUndecidable(
            String artifactName,
            String nodeId,
            String vcDescription,
            String reason
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("vc", truncate(vcDescription, 40));
        cause.put("reason", truncate(reason, 24));
        return new UnifiedDiagnosticEnvelope(
                "SMT",
                "SMT_UNDECIDABLE",
                artifactName + "#" + nodeId,
                cause,
                Map.of(),
                List.of("decidable_vc", truncate(reason, 24)),
                null,
                List.of("simplify_invariant", artifactName, nodeId)
        );
    }

    public static UnifiedDiagnosticEnvelope linearityViolation(
            String artifactName,
            String nodeId,
            String typeName,
            int actualConsumes
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("var", nodeId);
        cause.put("type", typeName);
        cause.put("uses", actualConsumes);
        return new UnifiedDiagnosticEnvelope(
                "EFFECT",
                "LINEARITY_VIOLATION",
                artifactName + "#" + nodeId,
                cause,
                Map.of(),
                List.of("linear_uses:1", "uses:" + actualConsumes),
                null,
                List.of("consume_once", nodeId, "Db.txCommit")
        );
    }

    public static UnifiedDiagnosticEnvelope typeError(
            String origin,
            String expected,
            String actual,
            String reason,
            String fixTarget
    ) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("reason", truncate(reason, 40));
        return new UnifiedDiagnosticEnvelope(
                "TYPE",
                "CONTRACT",
                origin,
                cause,
                Map.of(),
                List.of(truncate(expected, 32), truncate(actual, 32)),
                null,
                List.of("replace_node", fixTarget)
        );
    }

    private static Map<String, Object> trimCounterexample(Map<String, Object> cex) {
        Map<String, Object> out = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, Object> e : cex.entrySet()) {
            if (count >= 3) {
                break;
            }
            Object v = e.getValue();
            if (v instanceof String s && s.length() > 24) {
                v = s.substring(0, 24);
            }
            out.put(e.getKey(), v);
            count++;
        }
        return out;
    }

    private static String formatCompactCex(Map<String, Object> cex) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<String, Object> e : cex.entrySet()) {
            if (count >= 2) {
                break;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
            count++;
        }
        return sb.toString();
    }

    private static Map<String, Object> trimSlice(Map<String, Object> slice) {
        if (slice == null || slice.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, Object> e : slice.entrySet()) {
            if (count >= 3) {
                break;
            }
            Object v = e.getValue();
            if (v instanceof String s && s.length() > 28) {
                v = s.substring(0, 28);
            }
            out.put(e.getKey(), v);
            count++;
        }
        return out;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
