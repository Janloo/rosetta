package dev.rosetta.expenseflow.controller;

import dev.rosetta.expenseflow.config.WebAuthConfig;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ApiErrorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ClaimStatus;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CreateClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.DecideClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseClaimResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.IssueVoucherRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.PageResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.SubmitClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.UpdateClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.VoucherFormat;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.VoucherResponse;
import dev.rosetta.expenseflow.service.ExpenseFlowService;
import dev.rosetta.expenseflow.service.VoucherWriterService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/claims")
@Tag(name = "Expense Claims", description = "Expense claim lifecycle and atomic voucher export")
public class ClaimController {

    private final ExpenseFlowService service;
    private final VoucherWriterService voucherWriterService;

    public ClaimController(ExpenseFlowService service, VoucherWriterService voucherWriterService) {
        this.service = service;
        this.voucherWriterService = voucherWriterService;
    }

    @PostMapping
    @Operation(operationId = "createClaim", summary = "Create draft expense claim")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Claim created"),
            @ApiResponse(responseCode = "400", description = "Malformed request",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Cost center not found",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Inactive cost center",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation or cap error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<ExpenseClaimResponse> create(
            @Valid @RequestBody CreateClaimRequest request,
            HttpServletRequest httpRequest
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.createClaim(request, WebAuthConfig.requireActor(httpRequest)));
    }

    @GetMapping
    @Operation(operationId = "listClaims", summary = "List expense claims")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Paginated expense claims"),
            @ApiResponse(responseCode = "400", description = "Invalid query parameter",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<PageResponse<ExpenseClaimResponse>> list(
            @RequestParam(required = false) ClaimStatus status,
            @RequestParam(required = false) @Size(min = 2, max = 24)
            @Pattern(regexp = "^[A-Z0-9-]+$", message = "must match ^[A-Z0-9-]+$") String costCenterCode,
            @RequestParam(required = false) UUID claimantId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        return ResponseEntity.ok(service.listClaims(status, costCenterCode, claimantId, page, size));
    }

    @GetMapping("/{id}")
    @Operation(operationId = "getClaim", summary = "Get expense claim by id")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Expense claim found"),
            @ApiResponse(responseCode = "400", description = "Invalid UUID",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Claim not found",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<ExpenseClaimResponse> get(@PathVariable UUID id) {
        return ResponseEntity.ok(service.getClaim(id));
    }

    @PutMapping("/{id}")
    @Operation(operationId = "updateClaim", summary = "Update draft expense claim")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Claim updated"),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden not owner",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Claim not found",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Not editable or optimistic lock conflict",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation or cap error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<ExpenseClaimResponse> update(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateClaimRequest request,
            HttpServletRequest httpRequest
    ) {
        return ResponseEntity.ok(service.updateClaim(id, request, WebAuthConfig.requireActor(httpRequest)));
    }

    @PostMapping("/{id}/submit")
    @Operation(operationId = "submitClaim", summary = "Submit draft claim for approval")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Claim submitted"),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden not owner",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Claim not found",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Invalid transition or optimistic lock conflict",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<ExpenseClaimResponse> submit(
            @PathVariable UUID id,
            @Valid @RequestBody SubmitClaimRequest request,
            HttpServletRequest httpRequest
    ) {
        return ResponseEntity.ok(service.submitClaim(id, request, WebAuthConfig.requireActor(httpRequest)));
    }

    @PostMapping("/{id}/decide")
    @Operation(operationId = "decideClaim", summary = "Approve or reject submitted claim")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Claim decided"),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden role or self-approval",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Claim not found",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Invalid transition or optimistic lock conflict",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<ExpenseClaimResponse> decide(
            @PathVariable UUID id,
            @Valid @RequestBody DecideClaimRequest request,
            HttpServletRequest httpRequest
    ) {
        return ResponseEntity.ok(service.decideClaim(id, request, WebAuthConfig.requireActor(httpRequest)));
    }

    @PostMapping("/{id}/voucher")
    @Operation(operationId = "issueVoucher", summary = "Issue atomic JSON or CSV voucher file for approved claim")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Voucher written atomically"),
            @ApiResponse(responseCode = "400", description = "Malformed request",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Claim not found",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Claim not approved or voucher already issued",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "503", description = "Voucher filesystem I/O error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<VoucherResponse> issueVoucher(
            @PathVariable UUID id,
            @Valid @RequestBody(required = false) IssueVoucherRequest request
    ) {
        VoucherFormat format = (request == null || request.format() == null)
                ? VoucherFormat.JSON
                : request.format();
        ExpenseClaimResponse claim = service.prepareVoucherClaim(id);
        VoucherResponse response = voucherWriterService.writeAtomicVoucher(claim, format);
        service.markVoucherIssued(id);
        return ResponseEntity.ok(response);
    }
}
