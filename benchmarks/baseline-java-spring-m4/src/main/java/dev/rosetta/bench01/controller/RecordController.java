package dev.rosetta.bench01.controller;

import dev.rosetta.bench01.domain.RecordStatus;
import dev.rosetta.bench01.dto.ApiErrorResponse;
import dev.rosetta.bench01.dto.CreateRecordRequest;
import dev.rosetta.bench01.dto.ExportRecordRequest;
import dev.rosetta.bench01.dto.ExportRecordResponse;
import dev.rosetta.bench01.dto.RecordPageResponse;
import dev.rosetta.bench01.dto.RecordResponse;
import dev.rosetta.bench01.dto.UpdateRecordRequest;
import dev.rosetta.bench01.service.RecordExportService;
import dev.rosetta.bench01.service.RecordService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/records")
@Tag(name = "Records", description = "Record CRUD, paginated query, optimistic locking, and atomic file export")
public class RecordController {

    private final RecordService recordService;
    private final RecordExportService recordExportService;

    public RecordController(RecordService recordService, RecordExportService recordExportService) {
        this.recordService = recordService;
        this.recordExportService = recordExportService;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createRecord", summary = "Create a new record in DRAFT status (version 1)")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "201",
                    description = "Record created",
                    headers = @Header(name = "Location", description = "URI of the created record", schema = @Schema(type = "string")),
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = RecordResponse.class))
            ),
            @ApiResponse(responseCode = "400", description = "Malformed request", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Duplicate code", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation error", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "500", description = "Internal error", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<RecordResponse> createRecord(@Valid @NotNull @RequestBody CreateRecordRequest request) {
        RecordResponse created = recordService.createRecord(request);
        URI location = URI.create("/records/" + created.id());
        return ResponseEntity.created(location).body(created);
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "listRecords", summary = "List records with optional status filter and deterministic pagination")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Paginated records", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = RecordPageResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid query parameter", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Pagination constraint violation", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<RecordPageResponse> listRecords(
            @Parameter(description = "Optional status filter")
            @RequestParam(name = "status", required = false) RecordStatus status,
            @Parameter(description = "Zero-based page index (>= 0)")
            @RequestParam(name = "page", defaultValue = "0") @Min(0) Integer page,
            @Parameter(description = "Page size (1..100)")
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) Integer size
    ) {
        return ResponseEntity.ok(recordService.listRecords(status, page, size));
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getRecordById", summary = "Fetch a single record by UUID")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Record found", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = RecordResponse.class))),
            @ApiResponse(responseCode = "400", description = "Malformed UUID", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Record not found", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<RecordResponse> getRecordById(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(recordService.getRecord(id));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateRecord", summary = "Update a record using optimistic lock version verification")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Record updated", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = RecordResponse.class))),
            @ApiResponse(responseCode = "400", description = "Malformed request", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Record not found", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Optimistic lock conflict or immutable archived record", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Validation error", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<RecordResponse> updateRecord(
            @PathVariable("id") UUID id,
            @Valid @NotNull @RequestBody UpdateRecordRequest request
    ) {
        return ResponseEntity.ok(recordService.updateRecord(id, request));
    }

    @DeleteMapping("/{id}")
    @Operation(operationId = "deleteRecord", summary = "Delete an existing record by UUID")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Record deleted"),
            @ApiResponse(responseCode = "400", description = "Malformed UUID", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Record not found", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<Void> deleteRecord(@PathVariable("id") UUID id) {
        recordService.deleteRecord(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/{id}/export", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "exportRecord", summary = "Atomically export a record JSON or CSV file to disk")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Record exported", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ExportRecordResponse.class))),
            @ApiResponse(responseCode = "400", description = "Malformed request", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Record not found", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Unsupported export format", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "503", description = "Filesystem export failure", content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ResponseEntity<ExportRecordResponse> exportRecord(
            @PathVariable("id") UUID id,
            @Valid @RequestBody(required = false) ExportRecordRequest request
    ) {
        return ResponseEntity.ok(recordExportService.exportRecord(id, request));
    }
}
