package dev.rosetta.runtime.core;

import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Closed optional algebra replacing {@code null} across all Rosetta boundaries.
 */
public sealed interface Opt<T> permits Opt.Some, Opt.None {

    record Some<T>(T value) implements Opt<T> {
        public Some {
            Objects.requireNonNull(value, "Opt.Some value must not be null");
        }
    }

    record None<T>() implements Opt<T> {
        private static final None<?> INSTANCE = new None<>();
    }

    static <T> Opt<T> some(T value) {
        return new Some<>(value);
    }

    @SuppressWarnings("unchecked")
    static <T> Opt<T> none() {
        return (Opt<T>) None.INSTANCE;
    }

    static <T> Opt<T> ofNullable(T value) {
        return value == null ? none() : new Some<>(value);
    }

    default boolean isSome() {
        return this instanceof Some<T>;
    }

    default boolean isNone() {
        return this instanceof None<T>;
    }

    default T unwrap() {
        if (this instanceof Some<T> s) {
            return s.value();
        }
        throw new NoSuchElementException("Attempted to unwrap Opt.None");
    }

    default T orElse(T fallback) {
        return this instanceof Some<T> s ? s.value() : fallback;
    }

    default T orElseGet(Supplier<? extends T> supplier) {
        return this instanceof Some<T> s ? s.value() : supplier.get();
    }

    default T orNull() {
        return this instanceof Some<T> s ? s.value() : null;
    }

    default <U> Opt<U> map(Function<? super T, ? extends U> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        if (this instanceof Some<T> s) {
            return ofNullable(mapper.apply(s.value()));
        }
        return none();
    }
}
