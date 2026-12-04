package dev.rosetta.expenseflow.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ExpenseFlowDtos {

    private ExpenseFlowDtos() {}

    public enum OperatorRole {
        EMPLOYEE,
        APPROVER
    }

    public enum ExpenseCategory {
        TRAVEL,
        MEALS,
        LODGING,
        HARDWARE,
        TRAINING
    }

    public enum ClaimStatus {
        DRAFT,
        SUBMITTED,
        APPROVED,
        REJECTED
    }

    public enum DecisionAction {
        APPROVE,
        REJECT
    }

    public enum VoucherFormat {
        JSON,
        CSV
    }

    @Schema(description = "Service health status")
    public record HealthResponse(String status) {}

    @Schema(description = "Field-level validation error without rejectedValue")
    public record FieldViolation(String field, String message) {}

    @Schema(description = "Standard sanitized error envelope")
    public record ApiErrorResponse(
            String code,
            String category,
            String message,
            List<FieldViolation> fieldErrors,
            Instant timestamp,
            String path
    ) {
        public ApiErrorResponse {
            fieldErrors = fieldErrors == null ? List.of() : List.copyOf(fieldErrors);
        }
    }

    @Schema(description = "Operator registration payload")
    public record RegisterOperatorRequest(
            @NotNull(message = "must not be null")
            @Size(min = 3, max = 120, message = "length must be between 3 and 120")
            @Pattern(regexp = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", message = "must be a valid email")
            String email,

            @NotNull(message = "must not be null")
            @Size(min = 1, max = 80, message = "length must be between 1 and 80")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String fullName,

            @NotNull(message = "must not be null")
            OperatorRole role,

            @NotNull(message = "must not be null")
            @Size(min = 15, max = 34, message = "length must be between 15 and 34")
            @Pattern(regexp = "^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$", message = "must be a valid IBAN")
            String iban,

            @NotNull(message = "must not be null")
            @Size(min = 8, max = 128, message = "length must be between 8 and 128")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String password
    ) {
        @Override
        public String toString() {
            return "RegisterOperatorRequest[REDACTED]";
        }
    }

    @Schema(description = "Operator login payload")
    public record LoginRequest(
            @NotNull(message = "must not be null")
            @Size(min = 3, max = 120, message = "length must be between 3 and 120")
            @Pattern(regexp = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", message = "must be a valid email")
            String email,

            @NotNull(message = "must not be null")
            @Size(min = 1, max = 128, message = "length must be between 1 and 128")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String password
    ) {
        @Override
        public String toString() {
            return "LoginRequest[REDACTED]";
        }
    }

    @Schema(description = "Authenticated operator payload (zero IBAN/password exposure)")
    public record AuthOperatorResponse(
            UUID id,
            String email,
            String fullName,
            OperatorRole role,
            String token
    ) {
        @Override
        public String toString() {
            return "AuthOperatorResponse[id=" + id + ", role=" + role + "]";
        }
    }

    @Schema(description = "Cost center creation payload")
    public record CreateCostCenterRequest(
            @NotNull(message = "must not be null")
            @Size(min = 2, max = 24, message = "length must be between 2 and 24")
            @Pattern(regexp = "^[A-Z0-9-]+$", message = "must match ^[A-Z0-9-]+$")
            String code,

            @NotNull(message = "must not be null")
            @Size(min = 1, max = 100, message = "length must be between 1 and 100")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String name,

            @NotNull(message = "must not be null")
            @Min(value = 100, message = "must be at least 100")
            @Max(value = 10_000_000, message = "must be at most 10000000")
            Long maxClaimCents,

            Boolean active
    ) {}

    @Schema(description = "Cost center representation")
    public record CostCenterResponse(
            UUID id,
            String code,
            String name,
            long maxClaimCents,
            boolean active,
            Instant createdAt
    ) {}

    @Schema(description = "Expense claim creation payload")
    public record CreateClaimRequest(
            @NotNull(message = "must not be null")
            @Size(min = 2, max = 24, message = "length must be between 2 and 24")
            @Pattern(regexp = "^[A-Z0-9-]+$", message = "must match ^[A-Z0-9-]+$")
            String costCenterCode,

            @NotNull(message = "must not be null")
            @Size(min = 1, max = 140, message = "length must be between 1 and 140")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String title,

            @NotNull(message = "must not be null")
            ExpenseCategory category,

            @NotNull(message = "must not be null")
            @Min(value = 1, message = "must be at least 1")
            @Max(value = 10_000_000, message = "must be at most 10000000")
            Long amountCents
    ) {}

    @Schema(description = "Draft expense claim update payload")
    public record UpdateClaimRequest(
            @NotNull(message = "must not be null")
            @Size(min = 1, max = 140, message = "length must be between 1 and 140")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String title,

            @NotNull(message = "must not be null")
            ExpenseCategory category,

            @NotNull(message = "must not be null")
            @Min(value = 1, message = "must be at least 1")
            @Max(value = 10_000_000, message = "must be at most 10000000")
            Long amountCents,

            @NotNull(message = "must not be null")
            @Min(value = 1, message = "must be at least 1")
            Long expectedVersion
    ) {}

    @Schema(description = "Submit claim transition payload")
    public record SubmitClaimRequest(
            @NotNull(message = "must not be null")
            @Min(value = 1, message = "must be at least 1")
            Long expectedVersion
    ) {}

    @Schema(description = "Approver decision payload")
    public record DecideClaimRequest(
            @NotNull(message = "must not be null")
            DecisionAction action,

            @NotNull(message = "must not be null")
            @Size(min = 1, max = 300, message = "length must be between 1 and 300")
            @Pattern(regexp = "^.*\\S.*$", message = "must not be blank")
            String decisionNote,

            @NotNull(message = "must not be null")
            @Min(value = 1, message = "must be at least 1")
            Long expectedVersion
    ) {}

    @Schema(description = "Expense claim representation")
    public record ExpenseClaimResponse(
            UUID id,
            UUID claimantId,
            UUID costCenterId,
            String costCenterCode,
            String title,
            ExpenseCategory category,
            long amountCents,
            int reimbursableCents,
            ClaimStatus status,
            UUID approverId,
            String decisionNote,
            long version,
            boolean voucherIssued,
            Instant createdAt,
            Instant updatedAt
    ) {}

    @Schema(description = "Optional voucher export format payload")
    public record IssueVoucherRequest(VoucherFormat format) {}

    @Schema(description = "Generated voucher file metadata")
    public record VoucherResponse(
            UUID claimId,
            VoucherFormat format,
            String fileName,
            long bytesWritten,
            String checksumSha256,
            Instant generatedAt
    ) {}

    @Schema(description = "Deterministic paginated response")
    public record PageResponse<T>(
            List<T> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
        public PageResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
