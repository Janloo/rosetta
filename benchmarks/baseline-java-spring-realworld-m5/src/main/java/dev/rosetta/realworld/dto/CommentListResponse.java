package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "Ordered list of comments for an article")
public record CommentListResponse(
        @Schema(description = "Article comments ordered chronologically ascending", requiredMode = Schema.RequiredMode.REQUIRED)
        List<CommentResponse> comments
) {
    public CommentListResponse {
        comments = comments == null ? List.of() : List.copyOf(comments);
    }
}
