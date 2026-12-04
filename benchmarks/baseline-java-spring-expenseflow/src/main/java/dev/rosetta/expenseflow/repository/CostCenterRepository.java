package dev.rosetta.expenseflow.repository;

import dev.rosetta.expenseflow.domain.CostCenterEntity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CostCenterRepository extends JpaRepository<CostCenterEntity, UUID> {

    boolean existsByCode(String code);

    Optional<CostCenterEntity> findByCode(String code);

    Page<CostCenterEntity> findByActive(boolean active, Pageable pageable);
}
