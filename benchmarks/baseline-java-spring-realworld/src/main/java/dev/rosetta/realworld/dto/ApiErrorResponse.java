package dev.rosetta.realworld.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@Schema(description = "Standard typed error contract for all non-2xx API responses")
public record ApiErrorResponse(
        @Schema(description = "Machine-readable error code", minLength = 1, example = "VALIDATION_ERROR", requiredMode = Schema.RequiredMode.REQUIRED)
        String code,

        @Schema(description = "Error taxonomy category", requiredMode = Schema.RequiredMode.REQUIRED)
        ErrorCategory category,

        @Schema(description = "Sanitized summary error message", minLength = 1, requiredMode = Schema.RequiredMode.REQUIRED)
        String message,

        @Schema(description = "Field-level validation violations (empty array for non-validation errors)", requiredMode = Schema.RequiredMode.REQUIRED)
        List<FieldViolation> fieldErrors,

        @Schema(description = "Error occurrence timestamp (UTC ISO-8601)", format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant timestamp,

        @Schema(description = "HTTP request path", minLength = 1, example = "/api/articles", requiredMode = Schema.RequiredMode.REQUIRED)
        String path
) {
    public ApiErrorResponse {
        fieldErrors = fieldErrors == null ? List.of() : List.copyOf(fieldErrors);
    }
}
