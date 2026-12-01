package dev.rosetta.bench01.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "records")
public class RecordEntity implements Persistable<UUID> {

    @Id
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "id", length = 36, nullable = false, updatable = false)
    private UUID id;

    @Column(name = "code", length = 32, nullable = false, unique = true)
    private String code;

    @Column(name = "title", length = 120, nullable = false)
    private String title;

    @Column(name = "amount", precision = 19, scale = 4, nullable = false)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "currency", length = 3, nullable = false)
    private Currency currency;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", length = 16, nullable = false)
    private RecordStatus status;

    @Column(name = "version", nullable = false)
    private Integer version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean newEntity;

    protected RecordEntity() {
        this.newEntity = false;
    }

    public static RecordEntity createNew(
            String code,
            String title,
            BigDecimal amount,
            Currency currency,
            Instant now
    ) {
        RecordEntity entity = new RecordEntity();
        entity.id = UUID.randomUUID();
        entity.code = Objects.requireNonNull(code, "code must not be null");
        entity.title = Objects.requireNonNull(title, "title must not be null");
        entity.amount = Objects.requireNonNull(amount, "amount must not be null");
        entity.currency = Objects.requireNonNull(currency, "currency must not be null");
        entity.status = RecordStatus.DRAFT;
        entity.version = 1;
        entity.createdAt = Objects.requireNonNull(now, "now must not be null");
        entity.updatedAt = now;
        entity.newEntity = true;
        return entity;
    }

    public static RecordEntity existing(
            UUID id,
            String code,
            String title,
            BigDecimal amount,
            Currency currency,
            RecordStatus status,
            Integer version,
            Instant createdAt,
            Instant updatedAt
    ) {
        RecordEntity entity = new RecordEntity();
        entity.id = Objects.requireNonNull(id, "id must not be null");
        entity.code = Objects.requireNonNull(code, "code must not be null");
        entity.title = Objects.requireNonNull(title, "title must not be null");
        entity.amount = Objects.requireNonNull(amount, "amount must not be null");
        entity.currency = Objects.requireNonNull(currency, "currency must not be null");
        entity.status = Objects.requireNonNull(status, "status must not be null");
        entity.version = Objects.requireNonNull(version, "version must not be null");
        entity.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        entity.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        entity.newEntity = false;
        return entity;
    }

    public void applyUpdate(String title, BigDecimal amount, Currency currency, RecordStatus status, Instant now) {
        this.title = Objects.requireNonNull(title, "title must not be null");
        this.amount = Objects.requireNonNull(amount, "amount must not be null");
        this.currency = Objects.requireNonNull(currency, "currency must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        Instant candidate = Objects.requireNonNull(now, "now must not be null");
        this.updatedAt = candidate.isAfter(this.updatedAt) ? candidate : this.updatedAt.plusNanos(1_000);
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public String getTitle() {
        return title;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public Currency getCurrency() {
        return currency;
    }

    public RecordStatus getStatus() {
        return status;
    }

    public Integer getVersion() {
        return version;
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
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof RecordEntity that)) {
            return false;
        }
        return Objects.equals(this.id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
