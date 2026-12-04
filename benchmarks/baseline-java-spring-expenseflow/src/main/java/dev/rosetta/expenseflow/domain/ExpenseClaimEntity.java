package dev.rosetta.expenseflow.domain;

import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ClaimStatus;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseCategory;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "expense_claims")
public class ExpenseClaimEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "claimant_id", nullable = false, updatable = false)
    private UUID claimantId;

    @Column(name = "cost_center_id", nullable = false, updatable = false)
    private UUID costCenterId;

    @Column(name = "cost_center_code", length = 24, nullable = false, updatable = false)
    private String costCenterCode;

    @Column(name = "title", length = 140, nullable = false)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(name = "category", length = 16, nullable = false)
    private ExpenseCategory category;

    @Column(name = "amount_cents", nullable = false)
    private long amountCents;

    @Column(name = "reimbursable_cents", nullable = false)
    private int reimbursableCents;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    private ClaimStatus status;

    @Column(name = "approver_id")
    private UUID approverId;

    @Column(name = "decision_note", length = 300)
    private String decisionNote;

    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "voucher_issued", nullable = false)
    private boolean voucherIssued;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean newEntity;

    protected ExpenseClaimEntity() {}

    public static ExpenseClaimEntity createDraft(
            UUID claimantId,
            UUID costCenterId,
            String costCenterCode,
            String title,
            ExpenseCategory category,
            long amountCents,
            int reimbursableCents,
            Instant now
    ) {
        ExpenseClaimEntity e = new ExpenseClaimEntity();
        e.id = UUID.randomUUID();
        e.claimantId = Objects.requireNonNull(claimantId);
        e.costCenterId = Objects.requireNonNull(costCenterId);
        e.costCenterCode = Objects.requireNonNull(costCenterCode);
        e.title = Objects.requireNonNull(title);
        e.category = Objects.requireNonNull(category);
        e.amountCents = amountCents;
        e.reimbursableCents = reimbursableCents;
        e.status = ClaimStatus.DRAFT;
        e.approverId = null;
        e.decisionNote = null;
        e.version = 1L;
        e.voucherIssued = false;
        e.createdAt = Objects.requireNonNull(now);
        e.updatedAt = now;
        e.newEntity = true;
        return e;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getClaimantId() {
        return claimantId;
    }

    public UUID getCostCenterId() {
        return costCenterId;
    }

    public String getCostCenterCode() {
        return costCenterCode;
    }

    public String getTitle() {
        return title;
    }

    public ExpenseCategory getCategory() {
        return category;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public int getReimbursableCents() {
        return reimbursableCents;
    }

    public ClaimStatus getStatus() {
        return status;
    }

    public UUID getApproverId() {
        return approverId;
    }

    public String getDecisionNote() {
        return decisionNote;
    }

    public long getVersion() {
        return version;
    }

    public boolean isVoucherIssued() {
        return voucherIssued;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof ExpenseClaimEntity that && Objects.equals(id, that.id));
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
