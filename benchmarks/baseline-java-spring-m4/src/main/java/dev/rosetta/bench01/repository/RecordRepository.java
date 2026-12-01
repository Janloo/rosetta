package dev.rosetta.bench01.repository;

import dev.rosetta.bench01.domain.Currency;
import dev.rosetta.bench01.domain.RecordEntity;
import dev.rosetta.bench01.domain.RecordStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RecordRepository extends JpaRepository<RecordEntity, UUID> {

    boolean existsByCode(String code);

    Page<RecordEntity> findByStatus(RecordStatus status, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE RecordEntity r
               SET r.title = :title,
                   r.amount = :amount,
                   r.currency = :currency,
                   r.status = :status,
                   r.version = r.version + 1,
                   r.updatedAt = :updatedAt
             WHERE r.id = :id
               AND r.version = :expectedVersion
               AND r.status <> dev.rosetta.bench01.domain.RecordStatus.ARCHIVED
            """)
    int updateWithOptimisticLock(
            @Param("id") UUID id,
            @Param("title") String title,
            @Param("amount") BigDecimal amount,
            @Param("currency") Currency currency,
            @Param("status") RecordStatus status,
            @Param("updatedAt") Instant updatedAt,
            @Param("expectedVersion") Integer expectedVersion
    );
}
