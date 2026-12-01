package dev.rosetta.runtime.port.http;

import dev.rosetta.runtime.core.Values;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Validated and schema-bound HTTP request passed into Rosetta {@code Artifact} nodes.
 */
public record HttpReq(
        Map<String, Object> path,
        Map<String, Object> query,
        Object body,
        String rawPath
) {
    public HttpReq {
        path = freeze(path);
        query = freeze(query);
        rawPath = (rawPath == null || rawPath.isBlank()) ? "/" : rawPath;
    }

    public Object pathParam(String name) {
        return path.get(name);
    }

    public Object queryParam(String name) {
        return query.get(name);
    }

    public Map<String, Object> bodyMap() {
        return Values.asMap(body);
    }

    private static Map<String, Object> freeze(Map<String, Object> src) {
        if (src == null || src.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }
}
