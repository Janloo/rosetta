package dev.rosetta.bench01.service;

import dev.rosetta.bench01.domain.RecordEntity;
import dev.rosetta.bench01.domain.RecordStatus;
import dev.rosetta.bench01.dto.CreateRecordRequest;
import dev.rosetta.bench01.dto.RecordPageResponse;
import dev.rosetta.bench01.dto.RecordResponse;
import dev.rosetta.bench01.dto.UpdateRecordRequest;
import dev.rosetta.bench01.exception.ArchivedRecordImmutableException;
import dev.rosetta.bench01.exception.DuplicateRecordCodeException;
import dev.rosetta.bench01.exception.OptimisticLockConflictException;
import dev.rosetta.bench01.exception.RecordNotFoundException;
import dev.rosetta.bench01.mapper.RecordMapper;
import dev.rosetta.bench01.repository.RecordRepository;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RecordService {

    static final Sort DEFAULT_SORT = Sort.by(
            Sort.Order.desc("createdAt"),
            Sort.Order.asc("id")
    );

    private final RecordRepository recordRepository;
    private final RecordMapper recordMapper;

    public RecordService(RecordRepository recordRepository, RecordMapper recordMapper) {
        this.recordRepository = recordRepository;
        this.recordMapper = recordMapper;
    }

    @Transactional
    public RecordResponse createRecord(CreateRecordRequest request) {
        if (recordRepository.existsByCode(request.code())) {
            throw new DuplicateRecordCodeException(request.code());
        }
        RecordEntity entity = RecordEntity.createNew(
                request.code(),
                request.title(),
                request.amount(),
                request.currency(),
                Instant.now()
        );
        RecordEntity saved = recordRepository.saveAndFlush(entity);
        return recordMapper.toResponse(saved);
    }

    @Transactional(readOnly = true)
    public RecordPageResponse listRecords(RecordStatus status, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, DEFAULT_SORT);
        Page<RecordEntity> result = status == null
                ? recordRepository.findAll(pageable)
                : recordRepository.findByStatus(status, pageable);
        return recordMapper.toPageResponse(result);
    }

    @Transactional(readOnly = true)
    public RecordResponse getRecord(UUID id) {
        RecordEntity entity = recordRepository.findById(id)
                .orElseThrow(() -> new RecordNotFoundException(id));
        return recordMapper.toResponse(entity);
    }

    @Transactional
    public RecordResponse updateRecord(UUID id, UpdateRecordRequest request) {
        RecordEntity existing = recordRepository.findById(id)
                .orElseThrow(() -> new RecordNotFoundException(id));
        if (existing.getStatus() == RecordStatus.ARCHIVED) {
            throw new ArchivedRecordImmutableException(id);
        }
        if (!Objects.equals(existing.getVersion(), request.expectedVersion())) {
            throw new OptimisticLockConflictException(id, request.expectedVersion(), existing.getVersion());
        }
        Instant now = Instant.now();
        Instant nextUpdatedAt = now.isAfter(existing.getUpdatedAt())
                ? now
                : existing.getUpdatedAt().plusNanos(1_000);
        int updatedRows = recordRepository.updateWithOptimisticLock(
                id,
                request.title(),
                request.amount(),
                request.currency(),
                request.status(),
                nextUpdatedAt,
                request.expectedVersion()
        );
        if (updatedRows == 0) {
            throw new OptimisticLockConflictException(id, request.expectedVersion(), existing.getVersion() + 1);
        }
        RecordEntity saved = recordRepository.findById(id)
                .orElseThrow(() -> new RecordNotFoundException(id));
        return recordMapper.toResponse(saved);
    }

    @Transactional
    public void deleteRecord(UUID id) {
        RecordEntity entity = recordRepository.findById(id)
                .orElseThrow(() -> new RecordNotFoundException(id));
        recordRepository.delete(entity);
        recordRepository.flush();
    }
}
