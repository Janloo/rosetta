package dev.rosetta.runtime.port.db;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Strict SQL identifier and ORDER BY clause allowlist validator preventing SQL injection.
 */
public final class SqlIdentifiers {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\A[a-z][a-z0-9_]{0,62}\\z");
    private static final Pattern ORDER_TERM_PATTERN = Pattern.compile(
            "\\A([a-z][a-z0-9_]{0,62})(?:\\s+(ASC|DESC|asc|desc))?\\z"
    );

    public record OrderSpec(String column, boolean ascending) {
    }

    private SqlIdentifiers() {
    }

    public static String requireValidIdentifier(String identifier, String kind) {
        if (identifier == null || !IDENTIFIER_PATTERN.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Invalid SQL " + kind + " identifier: " + identifier);
        }
        return identifier;
    }

    public static String quote(String identifier, String kind) {
        return "\"" + requireValidIdentifier(identifier, kind) + "\"";
    }

    public static String quote(String identifier) {
        return quote(identifier, "identifier");
    }

    public static List<OrderSpec> parseOrderBy(String orderByClause) {
        if (orderByClause == null || orderByClause.isBlank()) {
            return List.of(new OrderSpec("id", true));
        }
        String[] parts = orderByClause.split(",");
        List<OrderSpec> specs = new ArrayList<>(parts.length);
        for (String rawPart : parts) {
            String trimmed = rawPart.trim();
            Matcher m = ORDER_TERM_PATTERN.matcher(trimmed);
            if (!m.matches()) {
                throw new IllegalArgumentException("Invalid ORDER BY clause segment: " + trimmed);
            }
            String col = m.group(1);
            String dir = m.group(2);
            boolean asc = dir == null || dir.equalsIgnoreCase("ASC");
            specs.add(new OrderSpec(col, asc));
        }
        return List.copyOf(specs);
    }

    public static String formatOrderBySql(String orderByClause) {
        List<OrderSpec> specs = parseOrderBy(orderByClause);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < specs.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            OrderSpec spec = specs.get(i);
            sb.append('"').append(spec.column()).append('"').append(spec.ascending() ? " ASC" : " DESC");
        }
        return sb.toString();
    }

    public static String lower(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }
}
