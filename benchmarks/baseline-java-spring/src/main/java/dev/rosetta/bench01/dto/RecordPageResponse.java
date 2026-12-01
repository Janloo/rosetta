package dev.rosetta.bench01.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "Paginated record query result")
public record RecordPageResponse(
        @Schema(description = "Page items", requiredMode = Schema.RequiredMode.REQUIRED)
        List<RecordResponse> items,

        @Schema(description = "Zero-based page index", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        int page,

        @Schema(description = "Requested page size", minimum = "1", maximum = "100", requiredMode = Schema.RequiredMode.REQUIRED)
        int size,

        @Schema(description = "Total matching records", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        long totalItems,

        @Schema(description = "Total pages", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        int totalPages
) {
    public RecordPageResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
