package dev.rosetta.expenseflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
@Table(name = "cost_centers")
public class CostCenterEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "code", length = 24, nullable = false, unique = true)
    private String code;

    @Column(name = "name", length = 100, nullable = false)
    private String name;

    @Column(name = "max_claim_cents", nullable = false)
    private long maxClaimCents;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity;

    protected CostCenterEntity() {}

    public static CostCenterEntity createNew(String code, String name, long maxClaimCents, boolean active, Instant now) {
        CostCenterEntity e = new CostCenterEntity();
        e.id = UUID.randomUUID();
        e.code = Objects.requireNonNull(code);
        e.name = Objects.requireNonNull(name);
        e.maxClaimCents = maxClaimCents;
        e.active = active;
        e.createdAt = Objects.requireNonNull(now);
        e.newEntity = true;
        return e;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public long getMaxClaimCents() {
        return maxClaimCents;
    }

    public boolean isActive() {
        return active;
    }

    public Instant getCreatedAt() {
        return createdAt;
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
        return this == o || (o instanceof CostCenterEntity that && Objects.equals(id, that.id));
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
