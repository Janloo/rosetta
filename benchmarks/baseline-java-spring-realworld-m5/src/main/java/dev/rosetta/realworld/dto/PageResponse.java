package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "Deterministic paginated response wrapper")
public record PageResponse<T>(
        @Schema(description = "Page items", requiredMode = Schema.RequiredMode.REQUIRED)
        List<T> items,

        @Schema(description = "Zero-based page index", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        int page,

        @Schema(description = "Requested page size", minimum = "1", maximum = "100", requiredMode = Schema.RequiredMode.REQUIRED)
        int size,

        @Schema(description = "Total matching items", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        long totalItems,

        @Schema(description = "Total pages", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        int totalPages
) {
    public PageResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
