package dev.rosetta.expenseflow.domain;

import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.OperatorRole;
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
@Table(name = "operators")
public class OperatorEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "email", length = 120, nullable = false, unique = true)
    private String email;

    @Column(name = "full_name", length = 80, nullable = false)
    private String fullName;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", length = 16, nullable = false)
    private OperatorRole role;

    @Column(name = "iban", length = 34, nullable = false)
    private String iban;

    @Column(name = "password_hash", length = 255, nullable = false)
    private String passwordHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity;

    protected OperatorEntity() {}

    public static OperatorEntity createNew(
            String email,
            String fullName,
            OperatorRole role,
            String iban,
            String passwordHash,
            Instant now
    ) {
        OperatorEntity e = new OperatorEntity();
        e.id = UUID.randomUUID();
        e.email = Objects.requireNonNull(email);
        e.fullName = Objects.requireNonNull(fullName);
        e.role = Objects.requireNonNull(role);
        e.iban = Objects.requireNonNull(iban);
        e.passwordHash = Objects.requireNonNull(passwordHash);
        e.createdAt = Objects.requireNonNull(now);
        e.newEntity = true;
        return e;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getFullName() {
        return fullName;
    }

    public OperatorRole getRole() {
        return role;
    }

    public String getIban() {
        return iban;
    }

    public String getPasswordHash() {
        return passwordHash;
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
        return this == o || (o instanceof OperatorEntity that && Objects.equals(id, that.id));
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }

    @Override
    public String toString() {
        return "OperatorEntity[id=" + id + ", role=" + role + "]";
    }
}
