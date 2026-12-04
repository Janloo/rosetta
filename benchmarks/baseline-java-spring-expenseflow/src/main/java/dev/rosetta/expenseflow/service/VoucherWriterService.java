package dev.rosetta.expenseflow.service;

import dev.rosetta.expenseflow.config.AppProperties;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseClaimResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.VoucherFormat;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.VoucherResponse;
import dev.rosetta.expenseflow.exception.DomainException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class VoucherWriterService {

    private static final String CSV_HEADER =
            "id,claimantId,costCenterId,costCenterCode,title,category,"
                    + "amountCents,reimbursableCents,status,approverId,decisionNote,version,voucherIssued\n";

    private final AppProperties appProperties;
    private final ObjectMapper objectMapper;

    public VoucherWriterService(AppProperties appProperties, ObjectMapper objectMapper) {
        this.appProperties = appProperties;
        this.objectMapper = objectMapper;
    }

    public VoucherResponse writeAtomicVoucher(ExpenseClaimResponse claim, VoucherFormat format) {
        VoucherFormat effectiveFormat = format == null ? VoucherFormat.JSON : format;
        String ext = effectiveFormat == VoucherFormat.CSV ? "csv" : "json";
        String fileName = "voucher-" + claim.id() + "." + ext;
        Path exportDir = Path.of(appProperties.export().dir());
        Path target = exportDir.resolve(fileName);
        Path temp = null;
        try {
            Files.createDirectories(exportDir);
            byte[] payload = serializePayload(claim, effectiveFormat);
            temp = Files.createTempFile(exportDir, ".voucher-" + claim.id() + "-", ".tmp");
            writeAndForce(temp, payload);
            moveAtomically(temp, target);
            temp = null;
            return new VoucherResponse(
                    claim.id(), effectiveFormat, fileName, payload.length, sha256Hex(payload), Instant.now());
        } catch (IOException | JacksonException ex) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "VOUCHER_IO_ERROR", "FS_IO",
                    "Failed to write voucher file", ex);
        } finally {
            cleanupTemp(temp);
        }
    }

    private byte[] serializePayload(ExpenseClaimResponse claim, VoucherFormat format) throws JacksonException {
        if (format == VoucherFormat.CSV) {
            return toCsvBytes(claim);
        }
        return objectMapper.writeValueAsBytes(claim);
    }

    private static byte[] toCsvBytes(ExpenseClaimResponse claim) {
        String row = String.join(",",
                claim.id().toString(),
                claim.claimantId().toString(),
                claim.costCenterId().toString(),
                escapeCsv(claim.costCenterCode()),
                escapeCsv(claim.title()),
                claim.category().name(),
                Long.toString(claim.amountCents()),
                Integer.toString(claim.reimbursableCents()),
                claim.status().name(),
                claim.approverId() == null ? "" : claim.approverId().toString(),
                escapeCsv(claim.decisionNote()),
                Long.toString(claim.version()),
                Boolean.toString(claim.voucherIssued())
        );
        return (CSV_HEADER + row + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static String escapeCsv(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\r') >= 0
                || value.indexOf('\n') >= 0;
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String sha256Hex(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static void writeAndForce(Path file, byte[] payload) throws IOException {
        try (FileChannel channel = FileChannel.open(
                file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void cleanupTemp(Path temp) {
        if (temp == null) {
            return;
        }
        try {
            Files.deleteIfExists(temp);
        } catch (IOException ignored) {
            // best-effort cleanup of temp file on failure
        }
    }
}
