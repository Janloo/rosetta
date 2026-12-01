package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "Distinct lexicographically sorted article tags")
public record TagListResponse(
        @Schema(description = "Distinct tag names sorted ascending", requiredMode = Schema.RequiredMode.REQUIRED)
        List<String> tags
) {
    public TagListResponse {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
