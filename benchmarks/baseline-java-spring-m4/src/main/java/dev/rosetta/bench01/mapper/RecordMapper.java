package dev.rosetta.bench01.mapper;

import dev.rosetta.bench01.domain.RecordEntity;
import dev.rosetta.bench01.dto.ExportedRecordFile;
import dev.rosetta.bench01.dto.RecordPageResponse;
import dev.rosetta.bench01.dto.RecordResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Component;

@Component
public class RecordMapper {

    public RecordResponse toResponse(RecordEntity entity) {
        return new RecordResponse(
                entity.getId(),
                entity.getCode(),
                entity.getTitle(),
                entity.getAmount(),
                entity.getCurrency(),
                entity.getStatus(),
                entity.getVersion(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    public RecordPageResponse toPageResponse(Page<RecordEntity> page) {
        List<RecordResponse> items = page.getContent().stream()
                .map(this::toResponse)
                .toList();
        return new RecordPageResponse(
                items,
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages()
        );
    }

    public ExportedRecordFile toExportedFile(RecordResponse record, Instant exportedAt) {
        return new ExportedRecordFile(
                record.id(),
                record.code(),
                record.title(),
                record.amount(),
                record.currency(),
                record.status(),
                record.version(),
                record.createdAt(),
                record.updatedAt(),
                exportedAt
        );
    }
}
