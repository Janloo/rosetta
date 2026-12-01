package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

@Schema(description = "Payload for creating a new article")
public record CreateArticleRequest(
        @Schema(
                description = "Article title used to derive the unique slug",
                example = "How to train your dragon",
                minLength = 1,
                maxLength = 160,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 160, message = "length must be at most 160")
        String title,

        @Schema(
                description = "Short article summary",
                example = "Ever wonder how?",
                minLength = 1,
                maxLength = 300,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 300, message = "length must be at most 300")
        String description,

        @Schema(
                description = "Markdown article body",
                example = "You have to believe",
                minLength = 1,
                maxLength = 10000,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 10000, message = "length must be at most 10000")
        String body,

        @Schema(
                description = "Optional list of article tags",
                example = "[\"dragons\", \"training\"]",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Size(max = 20, message = "cannot exceed 20 tags")
        List<@NotBlank(message = "tag must not be blank") @Size(max = 40, message = "tag length must be at most 40") String> tagList
) {}
