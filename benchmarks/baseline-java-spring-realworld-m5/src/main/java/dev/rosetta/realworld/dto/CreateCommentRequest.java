package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "Payload for adding a comment to an article")
public record CreateCommentRequest(
        @Schema(
                description = "Comment body text",
                example = "Great article, thanks for sharing!",
                minLength = 1,
                maxLength = 2000,
                requiredMode = Schema.RequiredMode.REQUIRED
        )
        @NotBlank(message = "must not be blank")
        @Size(max = 2000, message = "length must be at most 2000")
        String body
) {}
