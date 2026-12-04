package dev.rosetta.expenseflow.controller;

import dev.rosetta.expenseflow.config.WebAuthConfig;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ApiErrorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CostCenterResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CreateCostCenterRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.PageResponse;
import dev.rosetta.expenseflow.service.ExpenseFlowService;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/cost-centers")
@Tag(name = "Cost Centers", description = "Cost center administration and lookup")
public class CostCenterController {

    private final ExpenseFlowService service;

    public CostCenterController(ExpenseFlowService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(operationId = "createCostCenter", summary = "Create cost center")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Cost center created"),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden role",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Duplicate cost center",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<CostCenterResponse> create(
            @Valid @RequestBody CreateCostCenterRequest request,
            HttpServletRequest httpRequest
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.createCostCenter(request, WebAuthConfig.requireActor(httpRequest)));
    }

    @GetMapping
    @Operation(operationId = "listCostCenters", summary = "List cost centers")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Paginated cost centers"),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<PageResponse<CostCenterResponse>> list(
            @RequestParam(required = false) Boolean active,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        return ResponseEntity.ok(service.listCostCenters(active, page, size));
    }
}
