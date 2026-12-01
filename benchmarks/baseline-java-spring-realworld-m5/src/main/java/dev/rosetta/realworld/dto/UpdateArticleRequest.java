package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

@Schema(description = "Payload for updating an existing article with optimistic locking")
public record UpdateArticleRequest(
        @Schema(
                description = "Updated article title used to recompute slug",
                example = "How to train your dragon v2",
                minLength = 1,
                maxLength = 160,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 160, message = "length must be at most 160")
        String title,

        @Schema(
                description = "Updated short article summary",
                example = "Updated guide",
                minLength = 1,
                maxLength = 300,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 300, message = "length must be at most 300")
        String description,

        @Schema(
                description = "Updated Markdown article body",
                example = "Updated body content",
                minLength = 1,
                maxLength = 10000,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 10000, message = "length must be at most 10000")
        String body,

        @Schema(
                description = "Updated list of article tags",
                example = "[\"dragons\", \"v2\"]",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(max = 20, message = "cannot exceed 20 tags")
        List<@NotBlank(message = "tag must not be blank") @Size(max = 40, message = "tag length must be at most 40") String> tagList,

        @Schema(
                description = "Expected optimistic lock version",
                example = "1",
                minimum = "1",
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotNull(message = "must not be null")
        @Min(value = 1, message = "must be at least 1")
        Integer expectedVersion,

        @Schema(
                description = "Optional flag to lock the article against subsequent edits and comments",
                example = "true",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        Boolean locked
) {}
