package dev.rosetta.bench01.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import dev.rosetta.bench01.config.ExportProperties;
import dev.rosetta.bench01.domain.Currency;
import dev.rosetta.bench01.domain.RecordStatus;
import dev.rosetta.bench01.dto.ExportFormat;
import dev.rosetta.bench01.dto.ExportRecordRequest;
import dev.rosetta.bench01.dto.ExportRecordResponse;
import dev.rosetta.bench01.dto.ExportedRecordFile;
import dev.rosetta.bench01.dto.RecordResponse;
import dev.rosetta.bench01.exception.ExportIoException;
import dev.rosetta.bench01.mapper.RecordMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class RecordExportServiceTest {

    @TempDir
    Path tempDir;

    @Mock
    private RecordService recordService;

    private JsonMapper jsonMapper;
    private RecordExportService exportService;

    @BeforeEach
    void setUp() {
        jsonMapper = JsonMapper.builder().findAndAddModules().build();
        exportService = new RecordExportService(
                recordService,
                new RecordMapper(),
                new ExportProperties(tempDir.resolve("nested-exports").toString()),
                jsonMapper
        );
    }

    @Test
    void exportRecordCreatesDirectoryAndWritesAtomicJsonAndCsvWithExactSha256() throws Exception {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-02-01T12:00:00Z");
        RecordResponse record = new RecordResponse(
                id, "EXP-1", "Invoice \"Alpha\", Q4", new BigDecimal("123.4500"),
                Currency.GBP, RecordStatus.ACTIVE, 2, now, now
        );
        when(recordService.getRecord(id)).thenReturn(record);

        // JSON export
        ExportRecordResponse jsonRes = exportService.exportRecord(id, null);
        assertThat(jsonRes.recordId()).isEqualTo(id);
        assertThat(jsonRes.format()).isEqualTo(ExportFormat.JSON);
        assertThat(jsonRes.fileName()).isEqualTo("record-" + id + ".json");

        Path exportDir = tempDir.resolve("nested-exports");
        Path jsonFile = exportDir.resolve(jsonRes.fileName());
        byte[] jsonRaw = Files.readAllBytes(jsonFile);
        assertThat(jsonRes.bytesWritten()).isEqualTo(jsonRaw.length);
        assertThat(jsonRes.checksumSha256()).isEqualTo(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jsonRaw)));

        ExportedRecordFile parsed = jsonMapper.readValue(jsonRaw, ExportedRecordFile.class);
        assertThat(parsed.id()).isEqualTo(id);
        assertThat(parsed.code()).isEqualTo("EXP-1");
        assertThat(parsed.currency()).isEqualTo(Currency.GBP);
        assertThat(parsed.version()).isEqualTo(2);

        // CSV export (RFC-4180 escaping)
        ExportRecordResponse csvRes = exportService.exportRecord(id, new ExportRecordRequest(ExportFormat.CSV));
        assertThat(csvRes.format()).isEqualTo(ExportFormat.CSV);
        assertThat(csvRes.fileName()).isEqualTo("record-" + id + ".csv");
        Path csvFile = exportDir.resolve(csvRes.fileName());
        byte[] csvRaw = Files.readAllBytes(csvFile);
        assertThat(csvRes.bytesWritten()).isEqualTo(csvRaw.length);
        assertThat(csvRes.checksumSha256()).isEqualTo(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(csvRaw)));
        String[] lines = new String(csvRaw, StandardCharsets.UTF_8).trim().split("\\r?\\n");
        assertThat(lines).hasSize(2);
        assertThat(lines[0]).isEqualTo("id,code,title,amount,currency,status,version,createdAt,updatedAt,exportedAt");
        assertThat(lines[1]).startsWith(id + ",EXP-1,\"Invoice \"\"Alpha\"\", Q4\",123.45,GBP,ACTIVE,2,");

        try (Stream<Path> walk = Files.list(exportDir)) {
            assertThat(walk.filter(p -> p.getFileName().toString().endsWith(".tmp"))).isEmpty();
        }
    }

    @Test
    void exportRecordWithDirectoryObstacleThrowsExportIoAndCleansTempFiles() throws IOException {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-02-01T12:00:00Z");
        RecordResponse record = new RecordResponse(
                id, "EXP-FAIL", "Blocked Export", new BigDecimal("50.00"),
                Currency.EUR, RecordStatus.DRAFT, 1, now, now
        );
        when(recordService.getRecord(id)).thenReturn(record);

        Path exportDir = tempDir.resolve("nested-exports");
        Path blockerDir = exportDir.resolve("record-" + id + ".json");
        Files.createDirectories(blockerDir);
        Files.writeString(blockerDir.resolve("blocker.txt"), "obstacle");

        assertThatThrownBy(() -> exportService.exportRecord(id, new ExportRecordRequest(ExportFormat.JSON)))
                .isInstanceOf(ExportIoException.class);

        try (Stream<Path> walk = Files.list(exportDir)) {
            assertThat(walk.filter(p -> p.getFileName().toString().endsWith(".tmp"))).isEmpty();
        }
    }
}
