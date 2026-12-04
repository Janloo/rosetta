package dev.rosetta.expenseflow.controller;

import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.HealthResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Health", description = "Service liveness probe")
public class HealthController {

    @GetMapping("/health")
    @SecurityRequirements
    @Operation(operationId = "healthCheck", summary = "Health check")
    @ApiResponse(responseCode = "200", description = "Service healthy")
    public ResponseEntity<HealthResponse> health() {
        return ResponseEntity.ok(new HealthResponse("UP"));
    }
}
