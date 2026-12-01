package dev.rosetta.runtime.core;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Deterministic paginated query result matching Rosetta's {@code page[T]} type.
 */
public record PageResult<T>(
        List<T> items,
        int page,
        int size,
        long totalItems,
        int totalPages
) {
    public PageResult {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static int computeTotalPages(long totalItems, int size) {
        if (size <= 0 || totalItems <= 0) {
            return 0;
        }
        return (int) ((totalItems + size - 1L) / size);
    }

    public <U> PageResult<U> mapItems(Function<? super T, ? extends U> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        List<U> mapped = items.stream().<U>map(mapper).toList();
        return new PageResult<>(mapped, page, size, totalItems, totalPages);
    }
}
