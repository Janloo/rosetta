package dev.rosetta.bench01.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.rosetta.bench01.dto.ExportFormat;
import dev.rosetta.bench01.dto.ExportRecordResponse;
import dev.rosetta.bench01.exception.ArchivedRecordImmutableException;
import dev.rosetta.bench01.exception.DuplicateRecordCodeException;
import dev.rosetta.bench01.exception.ExportIoException;
import dev.rosetta.bench01.exception.InvalidExportFormatException;
import dev.rosetta.bench01.exception.OptimisticLockConflictException;
import dev.rosetta.bench01.exception.RecordNotFoundException;
import dev.rosetta.bench01.service.RecordExportService;
import dev.rosetta.bench01.service.RecordService;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest({HealthController.class, RecordController.class})
class RecordControllerWebTest {

    private static final String DUMMY_SHA256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RecordService recordService;

    @MockitoBean
    private RecordExportService recordExportService;

    @Test
    void healthCheckReturnsUp() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void createRecordValidationCurrencyEnumAndMalformedJson() throws Exception {
        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"\",\"title\":\"Valid\",\"amount\":0}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.category").value("VALIDATION"))
                .andExpect(jsonPath("$.fieldErrors").isNotEmpty());

        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"C1\",\"title\":\"Valid\",\"amount\":10,\"currency\":\"JPY\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("currency"));

        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"C1\",\"title\":\"Valid\",\"amount\":10,\"currency\":\"EUR\",\"unexpected\":1}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("unexpected"));

        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"C1\","))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.category").value("CONTRACT"));
    }

    @Test
    void listRecordsPaginationAndQueryErrors() throws Exception {
        mockMvc.perform(get("/records").queryParam("page", "-1").queryParam("size", "10"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));

        mockMvc.perform(get("/records").queryParam("page", "0").queryParam("size", "101"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));

        mockMvc.perform(get("/records").queryParam("status", "BOGUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.category").value("CONTRACT"));
    }

    @Test
    void malformedUuidArchivedImmutableAndErrorMappings() throws Exception {
        mockMvc.perform(get("/records/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        UUID id = UUID.randomUUID();
        when(recordService.getRecord(id)).thenThrow(new RecordNotFoundException(id));
        mockMvc.perform(get("/records/" + id))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECORD_NOT_FOUND"))
                .andExpect(jsonPath("$.category").value("NOT_FOUND"));

        when(recordService.createRecord(any())).thenThrow(new DuplicateRecordCodeException("DUP"));
        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"DUP\",\"title\":\"Dup\",\"amount\":10,\"currency\":\"EUR\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_CODE"))
                .andExpect(jsonPath("$.category").value("DB_CONSTRAINT"));

        when(recordService.updateRecord(eq(id), any()))
                .thenThrow(new OptimisticLockConflictException(id, 1, 2));
        mockMvc.perform(put("/records/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"T\",\"amount\":10,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPTIMISTIC_LOCK_CONFLICT"))
                .andExpect(jsonPath("$.category").value("CONCURRENCY"));

        doThrow(new ArchivedRecordImmutableException(id)).when(recordService).updateRecord(eq(id), any());
        mockMvc.perform(put("/records/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"T\",\"amount\":10,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ARCHIVED_RECORD_IMMUTABLE"))
                .andExpect(jsonPath("$.category").value("INVARIANT"));
    }

    @Test
    void dataIntegrityMappingDistinguishesUniqueVsUnmappedConstraint() throws Exception {
        SQLException uniqueSql = new SQLException("Unique violation", "23505");
        when(recordService.createRecord(any())).thenThrow(new DataIntegrityViolationException("dup", uniqueSql));
        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"RACE\",\"title\":\"Race\",\"amount\":10,\"currency\":\"EUR\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_CODE"));

        SQLException checkSql = new SQLException("Check constraint failed", "23513");
        doThrow(new DataIntegrityViolationException("chk", checkSql))
                .when(recordService).createRecord(any());
        mockMvc.perform(post("/records")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"FLT1\",\"title\":\"__FLT1_TRIGGER__\",\"amount\":10,\"currency\":\"EUR\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.category").value("INTERNAL"));
    }

    @Test
    void exportEndpointValidationCsvAndIoFailure() throws Exception {
        UUID id = UUID.randomUUID();
        when(recordExportService.exportRecord(eq(id), any()))
                .thenReturn(new ExportRecordResponse(
                        id, ExportFormat.JSON, "record-" + id + ".json", 120L, DUMMY_SHA256, Instant.now()));

        mockMvc.perform(post("/records/" + id + "/export"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.format").value("JSON"))
                .andExpect(jsonPath("$.checksumSha256").value(DUMMY_SHA256));

        mockMvc.perform(post("/records/" + id + "/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"format\":\"XML\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("format"));

        when(recordExportService.exportRecord(eq(id), any()))
                .thenThrow(new InvalidExportFormatException("XML"));
        mockMvc.perform(post("/records/" + id + "/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"format\":\"JSON\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("format"));

        when(recordExportService.exportRecord(eq(id), any()))
                .thenThrow(new ExportIoException("Disk obstacle", new IOException("blocked")));
        mockMvc.perform(post("/records/" + id + "/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("EXPORT_IO_FAILURE"))
                .andExpect(jsonPath("$.category").value("FS_IO"));

        doThrow(new RuntimeException("unexpected")).when(recordService).deleteRecord(id);
        mockMvc.perform(delete("/records/" + id))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }
}
