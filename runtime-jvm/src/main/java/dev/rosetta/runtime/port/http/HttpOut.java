package dev.rosetta.runtime.port.http;

import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Outbound HTTP response emitted by Rosetta HTTP {@code Artifact}s, carrying
 * optional Channel-B {@link UnifiedDiagnosticEnvelope} for server-side fault sinks
 * while keeping Channel-A HTTP body strictly sanitized.
 */
public record HttpOut(
        int status,
        Object body,
        Map<String, String> headers,
        UnifiedDiagnosticEnvelope internalDiag
) {
    public HttpOut {
        headers = (headers == null || headers.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    public HttpOut withHeader(String name, String value) {
        Map<String, String> next = new LinkedHashMap<>(headers);
        next.put(name, value);
        return new HttpOut(status, body, next, internalDiag);
    }

    public HttpOut withDiagnostic(UnifiedDiagnosticEnvelope diagnostic) {
        return new HttpOut(status, body, headers, diagnostic);
    }
}
