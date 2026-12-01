package dev.rosetta.bench01.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.rosetta.bench01.domain.Currency;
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
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
class RecordServiceTest {

    @Mock
    private RecordRepository recordRepository;

    private RecordService recordService;

    @BeforeEach
    void setUp() {
        recordService = new RecordService(recordRepository, new RecordMapper());
    }

    @Test
    void createRecordPersistsDraftVersionOneWithCurrency() {
        CreateRecordRequest req = new CreateRecordRequest("REC-100", "Invoice One", new BigDecimal("42.50"), Currency.USD);
        when(recordRepository.existsByCode("REC-100")).thenReturn(false);
        when(recordRepository.saveAndFlush(any(RecordEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        RecordResponse res = recordService.createRecord(req);

        assertThat(res.id()).isNotNull();
        assertThat(res.code()).isEqualTo("REC-100");
        assertThat(res.title()).isEqualTo("Invoice One");
        assertThat(res.amount()).isEqualByComparingTo("42.50");
        assertThat(res.currency()).isEqualTo(Currency.USD);
        assertThat(res.status()).isEqualTo(RecordStatus.DRAFT);
        assertThat(res.version()).isEqualTo(1);
    }

    @Test
    void createRecordThrowsOnDuplicateCode() {
        when(recordRepository.existsByCode("REC-DUP")).thenReturn(true);

        assertThatThrownBy(() -> recordService.createRecord(
                new CreateRecordRequest("REC-DUP", "Dup", BigDecimal.ONE, Currency.EUR)))
                .isInstanceOf(DuplicateRecordCodeException.class);
    }

    @Test
    void getRecordReturnsMappedEntityOrThrowsNotFound() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        RecordEntity entity = RecordEntity.existing(id, "REC-GET", "Get Title", new BigDecimal("10.00"),
                Currency.EUR, RecordStatus.ACTIVE, 2, now, now);
        when(recordRepository.findById(id)).thenReturn(Optional.of(entity));

        RecordResponse res = recordService.getRecord(id);
        assertThat(res.id()).isEqualTo(id);
        assertThat(res.currency()).isEqualTo(Currency.EUR);
        assertThat(res.status()).isEqualTo(RecordStatus.ACTIVE);

        UUID missing = UUID.randomUUID();
        when(recordRepository.findById(missing)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> recordService.getRecord(missing)).isInstanceOf(RecordNotFoundException.class);
    }

    @Test
    void listRecordsSupportsUnfilteredAndStatusFilteredQueries() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        RecordEntity row = RecordEntity.existing(UUID.randomUUID(), "REC-L1", "Listed", new BigDecimal("19.99"),
                Currency.GBP, RecordStatus.DRAFT, 1, now, now);
        PageRequest expectedPageable = PageRequest.of(0, 10, RecordService.DEFAULT_SORT);

        when(recordRepository.findAll(expectedPageable)).thenReturn(new PageImpl<>(List.of(row), expectedPageable, 1));
        RecordPageResponse unfiltered = recordService.listRecords(null, 0, 10);
        assertThat(unfiltered.items()).hasSize(1);
        assertThat(unfiltered.totalItems()).isEqualTo(1);

        when(recordRepository.findByStatus(eq(RecordStatus.DRAFT), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(row), expectedPageable, 1));
        RecordPageResponse filtered = recordService.listRecords(RecordStatus.DRAFT, 0, 10);
        assertThat(filtered.items()).hasSize(1);
        assertThat(filtered.items().getFirst().status()).isEqualTo(RecordStatus.DRAFT);
    }

    @Test
    void updateRecordChecksArchivedImmutabilityAndOptimisticVersion() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        RecordEntity activeEntity = RecordEntity.existing(id, "REC-UPD", "Old", new BigDecimal("5.00"),
                Currency.EUR, RecordStatus.ACTIVE, 2, now, now);
        RecordEntity archivedEntity = RecordEntity.existing(id, "REC-UPD", "New", new BigDecimal("9.50"),
                Currency.GBP, RecordStatus.ARCHIVED, 3, now, now.plusSeconds(1));

        // 1. Stale version on ACTIVE -> OptimisticLockConflictException
        when(recordRepository.findById(id)).thenReturn(Optional.of(activeEntity));
        assertThatThrownBy(() -> recordService.updateRecord(
                id,
                new UpdateRecordRequest("Stale", new BigDecimal("9.50"), Currency.EUR, RecordStatus.ACTIVE, 1)
        )).isInstanceOf(OptimisticLockConflictException.class);

        // 2. Concurrent race (updateWithOptimisticLock returns 0) -> OptimisticLockConflictException
        when(recordRepository.findById(id)).thenReturn(Optional.of(activeEntity));
        when(recordRepository.updateWithOptimisticLock(
                eq(id), eq("Race"), eq(new BigDecimal("9.50")), eq(Currency.EUR), eq(RecordStatus.ACTIVE), any(Instant.class), eq(2)
        )).thenReturn(0);
        assertThatThrownBy(() -> recordService.updateRecord(
                id,
                new UpdateRecordRequest("Race", new BigDecimal("9.50"), Currency.EUR, RecordStatus.ACTIVE, 2)
        )).isInstanceOf(OptimisticLockConflictException.class);

        // 3. Transition ACTIVE -> ARCHIVED (v2 -> v3) succeeds
        when(recordRepository.findById(id)).thenReturn(Optional.of(activeEntity), Optional.of(archivedEntity));
        when(recordRepository.updateWithOptimisticLock(
                eq(id), eq("New"), eq(new BigDecimal("9.50")), eq(Currency.GBP), eq(RecordStatus.ARCHIVED), any(Instant.class), eq(2)
        )).thenReturn(1);

        RecordResponse updated = recordService.updateRecord(
                id,
                new UpdateRecordRequest("New", new BigDecimal("9.50"), Currency.GBP, RecordStatus.ARCHIVED, 2)
        );
        assertThat(updated.title()).isEqualTo("New");
        assertThat(updated.currency()).isEqualTo(Currency.GBP);
        assertThat(updated.status()).isEqualTo(RecordStatus.ARCHIVED);
        assertThat(updated.version()).isEqualTo(3);

        // 4. MNT-2: Updating an already ARCHIVED record -> ArchivedRecordImmutableException
        when(recordRepository.findById(id)).thenReturn(Optional.of(archivedEntity));
        assertThatThrownBy(() -> recordService.updateRecord(
                id,
                new UpdateRecordRequest("Illegal", new BigDecimal("12.00"), Currency.USD, RecordStatus.ACTIVE, 3)
        )).isInstanceOf(ArchivedRecordImmutableException.class);
    }

    @Test
    void deleteRecordDeletesExistingOrThrowsNotFound() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        RecordEntity entity = RecordEntity.existing(id, "REC-DEL", "Del", BigDecimal.TEN,
                Currency.EUR, RecordStatus.DRAFT, 1, now, now);
        when(recordRepository.findById(id)).thenReturn(Optional.of(entity));

        recordService.deleteRecord(id);
        verify(recordRepository).delete(entity);
        verify(recordRepository).flush();

        UUID missing = UUID.randomUUID();
        when(recordRepository.findById(missing)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> recordService.deleteRecord(missing)).isInstanceOf(RecordNotFoundException.class);
    }
}
