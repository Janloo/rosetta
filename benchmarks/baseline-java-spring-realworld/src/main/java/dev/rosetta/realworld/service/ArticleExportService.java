package dev.rosetta.realworld.service;

import dev.rosetta.realworld.config.ExportProperties;
import dev.rosetta.realworld.dto.ArticleResponse;
import dev.rosetta.realworld.dto.ExportArticleRequest;
import dev.rosetta.realworld.dto.ExportArticleResponse;
import dev.rosetta.realworld.dto.ExportFormat;
import dev.rosetta.realworld.dto.ExportedArticleFile;
import dev.rosetta.realworld.exception.ExportIoException;
import dev.rosetta.realworld.exception.InvalidExportFormatException;
import dev.rosetta.realworld.mapper.RealWorldMapper;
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
public class ArticleExportService {

    private static final Logger log = LoggerFactory.getLogger(ArticleExportService.class);

    private final ArticleService articleService;
    private final RealWorldMapper mapper;
    private final ExportProperties exportProperties;
    private final JsonMapper jsonMapper;

    public ArticleExportService(
            ArticleService articleService,
            RealWorldMapper mapper,
            ExportProperties exportProperties,
            JsonMapper jsonMapper
    ) {
        this.articleService = articleService;
        this.mapper = mapper;
        this.exportProperties = exportProperties;
        this.jsonMapper = jsonMapper;
    }

    public ExportArticleResponse exportArticle(String slug, ExportArticleRequest request) {
        ExportFormat format = resolveFormat(request);
        ArticleResponse article = articleService.getArticleBySlug(slug);

        Instant exportedAt = Instant.now();
        String fileName = "article-" + article.slug() + ".json";
        ExportedArticleFile exportedFile = mapper.toExportedArticleFile(article, exportedAt);

        byte[] payloadBytes = serializeJsonPayload(exportedFile);
        writeAtomically(article.id(), fileName, payloadBytes);

        return new ExportArticleResponse(
                article.id(),
                article.slug(),
                format,
                fileName,
                payloadBytes.length,
                exportedAt
        );
    }

    private ExportFormat resolveFormat(ExportArticleRequest request) {
        if (request == null || request.format() == null) {
            return ExportFormat.JSON;
        }
        if (request.format() != ExportFormat.JSON) {
            throw new InvalidExportFormatException(request.format().name());
        }
        return request.format();
    }

    private byte[] serializeJsonPayload(ExportedArticleFile exportedFile) {
        try {
            return jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(exportedFile);
        } catch (JacksonException ex) {
            throw new ExportIoException("Failed to serialize article export payload", ex);
        }
    }

    private void writeAtomically(UUID articleId, String fileName, byte[] payloadBytes) {
        Path exportDir = Path.of(exportProperties.dir()).toAbsolutePath().normalize();
        Path target = exportDir.resolve(fileName).normalize();
        Path tempFile = null;
        try {
            if (!target.startsWith(exportDir)) {
                throw new IOException("Export target path escapes configured export directory");
            }
            Files.createDirectories(exportDir);
            if (Files.isDirectory(target)) {
                throw new IOException("Export target path is an existing directory");
            }
            tempFile = Files.createTempFile(exportDir, ".article-" + articleId + "-", ".tmp");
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
