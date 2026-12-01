package dev.rosetta.runtime.port;

import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Mandatory boundary sanitization adapter for foreign JVM/Maven dependencies:
 * converts {@code null -> Opt.none()} and traps any {@code Throwable -> Outcome.Err("ExtErr", ...)}
 * without leaking raw Java stack traces into Rosetta artifacts or external responses.
 */
public final class ExtPortAdapter implements ExtPort {

    @FunctionalInterface
    public interface ThrowingSupplier<T> {
        T get() throws Throwable;
    }

    @FunctionalInterface
    public interface ThrowingOp {
        Object apply(List<Object> args) throws Throwable;
    }

    private final String coordinate;
    private final Map<String, ThrowingOp> operations;

    public ExtPortAdapter(String coordinate, Map<String, ThrowingOp> operations) {
        this.coordinate = Objects.requireNonNull(coordinate, "coordinate");
        this.operations = operations == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(operations));
    }

    public static Builder builder(String coordinate) {
        return new Builder(coordinate);
    }

    @Override
    public String coordinate() {
        return coordinate;
    }

    @Override
    public Outcome<Opt<Object>> call(String op, List<Object> args) {
        Objects.requireNonNull(op, "op");
        ThrowingOp target = operations.get(op);
        if (target == null) {
            return Outcome.err(
                    "ExtErr",
                    Map.of("kind", "UnsupportedOp", "msg", "Unregistered operation: " + op),
                    Map.of("port", "Ext", "coordinate", coordinate, "op", op, "foreign_type", "UnsupportedOperationException")
            );
        }
        List<Object> safeArgs = args == null ? List.of() : args;
        return invokeSanitized(coordinate, op, () -> target.apply(safeArgs));
    }

    public static <T> Outcome<Opt<T>> invokeSanitized(
            String coordinate,
            String op,
            ThrowingSupplier<T> call
    ) {
        Objects.requireNonNull(coordinate, "coordinate");
        Objects.requireNonNull(op, "op");
        Objects.requireNonNull(call, "call");
        try {
            T raw = call.get();
            return Outcome.ok(Opt.ofNullable(raw));
        } catch (OutOfMemoryError fatal) {
            throw fatal;
        } catch (Throwable t) {
            String kind = t.getClass().getSimpleName();
            if (kind.isEmpty()) {
                kind = "ForeignThrowable";
            }
            String safeMsg = sanitizeForeignMessage(t);
            return Outcome.err(
                    "ExtErr",
                    Map.of("kind", kind, "msg", safeMsg),
                    Map.of(
                            "port", "Ext",
                            "coordinate", coordinate,
                            "op", op,
                            "foreign_type", t.getClass().getName(),
                            "msg", safeMsg
                    )
            );
        }
    }

    private static String sanitizeForeignMessage(Throwable t) {
        String raw = t.getMessage();
        if (raw == null || raw.isBlank()) {
            return t.getClass().getSimpleName();
        }
        int newline = raw.indexOf('\n');
        String singleLine = (newline >= 0 ? raw.substring(0, newline) : raw).replace('\r', ' ').trim();
        singleLine = singleLine.replaceAll("(?i)\\bat\\s+[a-z0-9_$.]+\\([^)]*\\)", "");
        singleLine = singleLine.replaceAll("[A-Za-z]:\\\\[^\\s,;\"']+", "<path>");
        singleLine = singleLine.replaceAll("/(?:tmp|var|etc|home|srv|usr|opt|root|node_modules|site-packages)/[^\\s,;\"']+", "<path>");
        singleLine = singleLine.replaceAll("eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}(?:\\.[A-Za-z0-9_-]+)?", "[REDACTED]");
        singleLine = singleLine.trim();
        if (singleLine.length() > 160) {
            singleLine = singleLine.substring(0, 160);
        }
        return singleLine.isEmpty() ? t.getClass().getSimpleName() : singleLine;
    }

    public static final class Builder {
        private final String coordinate;
        private final Map<String, ThrowingOp> ops = new LinkedHashMap<>();

        private Builder(String coordinate) {
            this.coordinate = Objects.requireNonNull(coordinate, "coordinate");
        }

        public Builder op(String name, ThrowingOp handler) {
            ops.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(handler, "handler"));
            return this;
        }

        public ExtPortAdapter build() {
            return new ExtPortAdapter(coordinate, ops);
        }
    }
}
