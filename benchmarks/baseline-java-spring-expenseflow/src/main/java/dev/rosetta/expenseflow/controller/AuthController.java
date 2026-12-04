package dev.rosetta.expenseflow.controller;

import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ApiErrorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.AuthOperatorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.LoginRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.RegisterOperatorRequest;
import dev.rosetta.expenseflow.service.ExpenseFlowService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Authentication", description = "Operator registration and authentication")
public class AuthController {

    private final ExpenseFlowService service;

    public AuthController(ExpenseFlowService service) {
        this.service = service;
    }

    @PostMapping("/api/operators")
    @SecurityRequirements
    @Operation(operationId = "registerOperator", summary = "Register operator")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Operator registered"),
            @ApiResponse(responseCode = "400", description = "Malformed request",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Duplicate operator",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<AuthOperatorResponse> register(@Valid @RequestBody RegisterOperatorRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.registerOperator(request));
    }

    @PostMapping("/api/auth/login")
    @SecurityRequirements
    @Operation(operationId = "loginOperator", summary = "Login operator")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Authenticated operator"),
            @ApiResponse(responseCode = "400", description = "Malformed request",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Invalid credentials",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation error",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<AuthOperatorResponse> login(@Valid @RequestBody LoginRequest request) {
        return ResponseEntity.ok(service.login(request));
    }
}
