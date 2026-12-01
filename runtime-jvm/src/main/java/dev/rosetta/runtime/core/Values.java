package dev.rosetta.runtime.core;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic runtime value projection and equality helpers designed for
 * clean ASM bytecode emission and replay deserialization fidelity.
 */
public final class Values {

    private Values() {
    }

    public static String asString(Object v) {
        Object u = unwrapOpt(v);
        if (u == null) {
            throw new IllegalArgumentException("Cannot convert null to str");
        }
        return u instanceof String s ? s : u.toString();
    }

    public static int asInt(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof Number n) {
            return n.intValue();
        }
        if (u instanceof String s) {
            return Integer.parseInt(s);
        }
        throw new IllegalArgumentException("Cannot convert to int: " + u);
    }

    public static long asLong(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof Number n) {
            return n.longValue();
        }
        if (u instanceof String s) {
            return Long.parseLong(s);
        }
        throw new IllegalArgumentException("Cannot convert to long: " + u);
    }

    public static boolean asBool(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof Boolean b) {
            return b;
        }
        if (u instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        throw new IllegalArgumentException("Cannot convert to bool: " + u);
    }

    public static BigDecimal asDec(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof BigDecimal bd) {
            return bd;
        }
        if (u instanceof Integer || u instanceof Long) {
            return BigDecimal.valueOf(((Number) u).longValue());
        }
        if (u instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        if (u instanceof String s) {
            return new BigDecimal(s);
        }
        throw new IllegalArgumentException("Cannot convert to dec: " + u);
    }

    public static UUID asUuid(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof UUID id) {
            return id;
        }
        if (u instanceof String s) {
            return UUID.fromString(s);
        }
        throw new IllegalArgumentException("Cannot convert to uuid: " + u);
    }

    public static Instant asTime(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof Instant inst) {
            return inst;
        }
        if (u instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (u instanceof String s) {
            return Instant.parse(s);
        }
        throw new IllegalArgumentException("Cannot convert to time: " + u);
    }

    public static byte[] asBytes(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof byte[] b) {
            return b;
        }
        if (u instanceof String s) {
            return Base64.getDecoder().decode(s);
        }
        throw new IllegalArgumentException("Cannot convert to bytes: " + u);
    }

    public static byte[] utf8Bytes(String text) {
        return Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException("Expected Map record value, got: " + (u == null ? "null" : u.getClass().getName()));
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof List<?> l) {
            return (List<Object>) l;
        }
        throw new IllegalArgumentException("Expected List value, got: " + (u == null ? "null" : u.getClass().getName()));
    }

    @SuppressWarnings("unchecked")
    public static Opt<Object> asOpt(Object v) {
        if (v instanceof Opt<?> opt) {
            return (Opt<Object>) opt;
        }
        return Opt.ofNullable(v);
    }

    public static Object getField(Object target, String field) {
        if (target instanceof Map<?, ?> map) {
            return map.get(field);
        }
        if (target instanceof PageResult<?> page) {
            return switch (field) {
                case "items" -> page.items();
                case "page" -> page.page();
                case "size" -> page.size();
                case "totalItems" -> page.totalItems();
                case "totalPages" -> page.totalPages();
                default -> throw new IllegalArgumentException("Unknown PageResult field: " + field);
            };
        }
        throw new IllegalArgumentException("Cannot read field '" + field + "' from " + target);
    }

    public static Map<String, Object> recordOf(Object... keyValues) {
        if ((keyValues.length & 1) != 0) {
            throw new IllegalArgumentException("recordOf requires even key/value pairs");
        }
        Map<String, Object> map = new LinkedHashMap<>(keyValues.length / 2);
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }

    public static boolean eq(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a instanceof BigDecimal da && b instanceof BigDecimal db) {
            return da.compareTo(db) == 0;
        }
        if (a instanceof Number na && b instanceof Number nb
                && !(a instanceof BigDecimal) && !(b instanceof BigDecimal)) {
            return na.longValue() == nb.longValue();
        }
        if ((a instanceof UUID || b instanceof UUID) && (a instanceof String || b instanceof String)) {
            return a.toString().equalsIgnoreCase(b.toString());
        }
        return Objects.equals(a, b);
    }

    private static Object unwrapOpt(Object v) {
        return v instanceof Opt.Some<?> s ? s.value() : v;
    }
}
