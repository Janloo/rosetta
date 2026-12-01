package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Schema(description = "JSON payload persisted inside exported article files")
public record ExportedArticleFile(
        @Schema(description = "Article UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,

        @Schema(description = "Article slug", minLength = 1, maxLength = 140, requiredMode = Schema.RequiredMode.REQUIRED)
        String slug,

        @Schema(description = "Article title", minLength = 1, maxLength = 160, requiredMode = Schema.RequiredMode.REQUIRED)
        String title,

        @Schema(description = "Article description", minLength = 1, maxLength = 300, requiredMode = Schema.RequiredMode.REQUIRED)
        String description,

        @Schema(description = "Article Markdown body", minLength = 1, maxLength = 10000, requiredMode = Schema.RequiredMode.REQUIRED)
        String body,

        @Schema(description = "Article tag list", requiredMode = Schema.RequiredMode.REQUIRED)
        List<String> tagList,

        @Schema(description = "Author UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID authorId,

        @Schema(description = "Author username", minLength = 1, maxLength = 40, requiredMode = Schema.RequiredMode.REQUIRED)
        String authorUsername,

        @Schema(description = "Total favorite count", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        int favoritesCount,

        @Schema(description = "Optimistic locking version", minimum = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        int version,

        @Schema(description = "Creation timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant createdAt,

        @Schema(description = "Last update timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant updatedAt,

        @Schema(description = "Estimated reading time in minutes", minimum = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        int readingTimeMinutes,

        @Schema(description = "Whether the article is locked", requiredMode = Schema.RequiredMode.REQUIRED)
        boolean locked,

        @Schema(description = "Export timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant exportedAt
) {
    public ExportedArticleFile {
        tagList = tagList == null ? List.of() : List.copyOf(tagList);
    }
}
