package dev.rosetta.bench01.service;

import dev.rosetta.bench01.config.ExportProperties;
import dev.rosetta.bench01.dto.ExportFormat;
import dev.rosetta.bench01.dto.ExportRecordRequest;
import dev.rosetta.bench01.dto.ExportRecordResponse;
import dev.rosetta.bench01.dto.ExportedRecordFile;
import dev.rosetta.bench01.dto.RecordResponse;
import dev.rosetta.bench01.exception.ExportIoException;
import dev.rosetta.bench01.exception.InvalidExportFormatException;
import dev.rosetta.bench01.mapper.RecordMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RecordExportService {

    private static final Logger log = LoggerFactory.getLogger(RecordExportService.class);

    private final RecordService recordService;
    private final RecordMapper recordMapper;
    private final ExportProperties exportProperties;
    private final JsonMapper jsonMapper;

    public RecordExportService(
            RecordService recordService,
            RecordMapper recordMapper,
            ExportProperties exportProperties,
            JsonMapper jsonMapper
    ) {
        this.recordService = recordService;
        this.recordMapper = recordMapper;
        this.exportProperties = exportProperties;
        this.jsonMapper = jsonMapper;
    }

    public ExportRecordResponse exportRecord(UUID id, ExportRecordRequest request) {
        ExportFormat format = resolveFormat(request);
        RecordResponse record = recordService.getRecord(id);

        Instant exportedAt = Instant.now();
        String fileName = "record-" + record.id() + ".json";
        ExportedRecordFile exportedFile = recordMapper.toExportedFile(record, exportedAt);

        byte[] payloadBytes = serializePayload(exportedFile);
        writeAtomically(record.id(), fileName, payloadBytes);

        return new ExportRecordResponse(record.id(), format, fileName, payloadBytes.length, exportedAt);
    }

    private ExportFormat resolveFormat(ExportRecordRequest request) {
        if (request == null || request.format() == null) {
            return ExportFormat.JSON;
        }
        if (request.format() != ExportFormat.JSON) {
            throw new InvalidExportFormatException(request.format().name());
        }
        return request.format();
    }

    private byte[] serializePayload(ExportedRecordFile exportedFile) {
        try {
            return jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(exportedFile);
        } catch (JacksonException ex) {
            throw new ExportIoException("Failed to serialize record export payload", ex);
        }
    }

    private void writeAtomically(UUID recordId, String fileName, byte[] payloadBytes) {
        Path exportDir = Path.of(exportProperties.dir());
        Path target = exportDir.resolve(fileName);
        Path tempFile = null;
        try {
            Files.createDirectories(exportDir);
            if (Files.isDirectory(target)) {
                throw new IOException("Export target path is an existing directory");
            }
            tempFile = Files.createTempFile(exportDir, ".record-" + recordId + "-", ".tmp");
            writeAndForce(tempFile, payloadBytes);
            moveAtomically(tempFile, target);
        } catch (IOException ex) {
            throw new ExportIoException("Failed to write atomic export file", ex);
        } finally {
            cleanupTempFile(tempFile);
        }
    }

    private void writeAndForce(Path tempFile, byte[] payloadBytes) throws IOException {
        try (FileChannel channel = FileChannel.open(
                tempFile,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
        )) {
            ByteBuffer buffer = ByteBuffer.wrap(payloadBytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private void moveAtomically(Path tempFile, Path target) throws IOException {
        try {
            Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void cleanupTempFile(Path tempFile) {
        if (tempFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException cleanupEx) {
            log.warn("Unable to clean up temporary export file {}", tempFile, cleanupEx);
        }
    }
}
