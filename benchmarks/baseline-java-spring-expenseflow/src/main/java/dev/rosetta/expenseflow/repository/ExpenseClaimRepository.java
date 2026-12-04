package dev.rosetta.expenseflow.repository;

import dev.rosetta.expenseflow.domain.ExpenseClaimEntity;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ClaimStatus;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseCategory;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ExpenseClaimRepository
        extends JpaRepository<ExpenseClaimEntity, UUID>, JpaSpecificationExecutor<ExpenseClaimEntity> {

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE ExpenseClaimEntity c
               SET c.title = :title,
                   c.category = :category,
                   c.amountCents = :amountCents,
                   c.reimbursableCents = :reimbursableCents,
                   c.version = c.version + 1,
                   c.updatedAt = :updatedAt
             WHERE c.id = :id
               AND c.status = :expectedStatus
               AND c.version = :expectedVersion
            """)
    int updateDraftWithOptimisticLock(
            @Param("id") UUID id,
            @Param("title") String title,
            @Param("category") ExpenseCategory category,
            @Param("amountCents") long amountCents,
            @Param("reimbursableCents") int reimbursableCents,
            @Param("updatedAt") Instant updatedAt,
            @Param("expectedStatus") ClaimStatus expectedStatus,
            @Param("expectedVersion") long expectedVersion
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE ExpenseClaimEntity c
               SET c.status = :nextStatus,
                   c.version = c.version + 1,
                   c.updatedAt = :updatedAt
             WHERE c.id = :id
               AND c.status = :expectedStatus
               AND c.version = :expectedVersion
            """)
    int submitWithOptimisticLock(
            @Param("id") UUID id,
            @Param("nextStatus") ClaimStatus nextStatus,
            @Param("updatedAt") Instant updatedAt,
            @Param("expectedStatus") ClaimStatus expectedStatus,
            @Param("expectedVersion") long expectedVersion
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE ExpenseClaimEntity c
               SET c.status = :nextStatus,
                   c.approverId = :approverId,
                   c.decisionNote = :decisionNote,
                   c.version = c.version + 1,
                   c.updatedAt = :updatedAt
             WHERE c.id = :id
               AND c.status = :expectedStatus
               AND c.version = :expectedVersion
            """)
    int decideWithOptimisticLock(
            @Param("id") UUID id,
            @Param("nextStatus") ClaimStatus nextStatus,
            @Param("approverId") UUID approverId,
            @Param("decisionNote") String decisionNote,
            @Param("updatedAt") Instant updatedAt,
            @Param("expectedStatus") ClaimStatus expectedStatus,
            @Param("expectedVersion") long expectedVersion
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE ExpenseClaimEntity c
               SET c.voucherIssued = true,
                   c.updatedAt = :updatedAt
             WHERE c.id = :id
               AND c.status = :expectedStatus
               AND c.voucherIssued = false
            """)
    int markVoucherIssued(
            @Param("id") UUID id,
            @Param("expectedStatus") ClaimStatus expectedStatus,
            @Param("updatedAt") Instant updatedAt
    );
}
