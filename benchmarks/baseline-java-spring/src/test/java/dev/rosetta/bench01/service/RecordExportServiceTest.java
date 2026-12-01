package dev.rosetta.bench01.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import dev.rosetta.bench01.config.ExportProperties;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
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
    void exportRecordCreatesDirectoryAndWritesAtomicJsonFile() throws IOException {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-02-01T12:00:00Z");
        RecordResponse record = new RecordResponse(
                id, "EXP-1", "Export Title", new BigDecimal("123.4500"), RecordStatus.ACTIVE, 2, now, now
        );
        when(recordService.getRecord(id)).thenReturn(record);

        ExportRecordResponse res = exportService.exportRecord(id, null);

        assertThat(res.recordId()).isEqualTo(id);
        assertThat(res.format()).isEqualTo(ExportFormat.JSON);
        assertThat(res.fileName()).isEqualTo("record-" + id + ".json");

        Path exportDir = tempDir.resolve("nested-exports");
        Path file = exportDir.resolve(res.fileName());
        assertThat(file).exists();
        byte[] raw = Files.readAllBytes(file);
        assertThat(res.bytesWritten()).isEqualTo(raw.length);

        ExportedRecordFile parsed = jsonMapper.readValue(raw, ExportedRecordFile.class);
        assertThat(parsed.id()).isEqualTo(id);
        assertThat(parsed.code()).isEqualTo("EXP-1");
        assertThat(parsed.version()).isEqualTo(2);

        try (Stream<Path> walk = Files.list(exportDir)) {
            assertThat(walk.filter(p -> p.getFileName().toString().endsWith(".tmp"))).isEmpty();
        }
    }

    @Test
    void exportRecordWithDirectoryObstacleThrowsExportIoAndCleansTempFiles() throws IOException {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-02-01T12:00:00Z");
        RecordResponse record = new RecordResponse(
                id, "EXP-FAIL", "Blocked Export", new BigDecimal("50.00"), RecordStatus.DRAFT, 1, now, now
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
