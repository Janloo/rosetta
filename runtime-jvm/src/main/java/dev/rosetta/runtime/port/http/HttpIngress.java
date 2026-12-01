package dev.rosetta.runtime.port.http;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Pure value-object representation of an incoming HTTP request before typed schema binding.
 * Fully JSON-serializable for deterministic {@code < 5 ms} {@code ReplayCapsule} execution.
 */
public record HttpIngress(
        String method,
        String rawPath,
        Map<String, String> pathParams,
        Map<String, String> queryParams,
        String rawBody,
        Map<String, String> headers
) {
    public HttpIngress {
        method = method == null ? "GET" : method;
        rawPath = (rawPath == null || rawPath.isBlank()) ? "/" : rawPath;
        pathParams = freeze(pathParams);
        queryParams = freeze(queryParams);
        rawBody = rawBody == null ? "" : rawBody;
        headers = freeze(headers);
    }

    public static HttpIngress of(
            String method,
            String rawPath,
            Map<String, String> pathParams,
            Map<String, String> queryParams,
            String rawBody
    ) {
        return new HttpIngress(method, rawPath, pathParams, queryParams, rawBody, Map.of());
    }

    private static Map<String, String> freeze(Map<String, String> src) {
        if (src == null || src.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>(src.size());
        for (Map.Entry<String, String> e : src.entrySet()) {
            Objects.requireNonNull(e.getKey(), "map key");
            copy.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }
}
