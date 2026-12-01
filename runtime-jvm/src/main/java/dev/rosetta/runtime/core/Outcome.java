package dev.rosetta.runtime.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Total Error Algebra sum type returned by every fallible Rosetta operation or Port.
 */
public sealed interface Outcome<T> permits Outcome.Ok, Outcome.Err {

    record Ok<T>(T value) implements Outcome<T> {
    }

    record Err<T>(String variant, Map<String, Object> fields, Map<String, Object> causeMeta) implements Outcome<T> {
        public Err {
            Objects.requireNonNull(variant, "Err variant must not be null");
            if (variant.isBlank()) {
                throw new IllegalArgumentException("Err variant must not be blank");
            }
            fields = freezeMap(fields);
            causeMeta = freezeMap(causeMeta);
        }

        public Object field(String key) {
            return fields.get(key);
        }

        @SuppressWarnings("unchecked")
        public <U> Err<U> retype() {
            return (Err<U>) this;
        }

        private static Map<String, Object> freezeMap(Map<String, Object> input) {
            if (input == null || input.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(input));
        }
    }

    static <T> Ok<T> ok(T value) {
        return new Ok<>(value);
    }

    static <T> Err<T> err(String variant) {
        return new Err<>(variant, Map.of(), Map.of());
    }

    static <T> Err<T> err(String variant, Map<String, Object> fields) {
        return new Err<>(variant, fields, Map.of());
    }

    static <T> Err<T> err(String variant, Map<String, Object> fields, Map<String, Object> causeMeta) {
        return new Err<>(variant, fields, causeMeta);
    }

    default boolean isOk() {
        return this instanceof Ok<T>;
    }

    default boolean isErr() {
        return this instanceof Err<T>;
    }

    default T unwrap() {
        if (this instanceof Ok<T> ok) {
            return ok.value();
        }
        Err<T> err = (Err<T>) this;
        throw new NoSuchElementException("Outcome is Err(" + err.variant() + "): " + err.fields());
    }

    default Err<T> unwrapErr() {
        if (this instanceof Err<T> err) {
            return err;
        }
        throw new NoSuchElementException("Outcome is Ok");
    }
}
