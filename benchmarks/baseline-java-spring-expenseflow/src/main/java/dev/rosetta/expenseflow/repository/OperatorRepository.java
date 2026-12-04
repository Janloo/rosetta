package dev.rosetta.expenseflow.repository;

import dev.rosetta.expenseflow.domain.OperatorEntity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OperatorRepository extends JpaRepository<OperatorEntity, UUID> {

    boolean existsByEmail(String email);

    Optional<OperatorEntity> findByEmail(String email);
}
