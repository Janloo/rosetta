package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "Persisted article comment representation")
public record CommentResponse(
        @Schema(description = "Comment UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,

        @Schema(description = "Parent article UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID articleId,

        @Schema(description = "Comment author UUID", format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID authorId,

        @Schema(description = "Comment author username", minLength = 1, maxLength = 40, requiredMode = Schema.RequiredMode.REQUIRED)
        String authorUsername,

        @Schema(description = "Comment body text", minLength = 1, maxLength = 2000, requiredMode = Schema.RequiredMode.REQUIRED)
        String body,

        @Schema(description = "Creation timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant createdAt
) {}
