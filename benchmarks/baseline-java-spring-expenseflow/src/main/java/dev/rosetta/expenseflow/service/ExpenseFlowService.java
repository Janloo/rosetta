package dev.rosetta.expenseflow.service;

import dev.rosetta.expenseflow.domain.CostCenterEntity;
import dev.rosetta.expenseflow.domain.ExpenseClaimEntity;
import dev.rosetta.expenseflow.domain.OperatorEntity;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.AuthOperatorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ClaimStatus;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CostCenterResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CreateClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CreateCostCenterRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.DecideClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.DecisionAction;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseCategory;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseClaimResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.LoginRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.OperatorRole;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.PageResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.RegisterOperatorRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.SubmitClaimRequest;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.UpdateClaimRequest;
import dev.rosetta.expenseflow.exception.DomainException;
import dev.rosetta.expenseflow.repository.CostCenterRepository;
import dev.rosetta.expenseflow.repository.ExpenseClaimRepository;
import dev.rosetta.expenseflow.repository.OperatorRepository;
import dev.rosetta.expenseflow.security.JwtPasswordService;
import dev.rosetta.expenseflow.security.JwtPasswordService.AuthenticatedOperator;
import jakarta.persistence.criteria.Predicate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExpenseFlowService {

    private final OperatorRepository operatorRepository;
    private final CostCenterRepository costCenterRepository;
    private final ExpenseClaimRepository expenseClaimRepository;
    private final JwtPasswordService jwtPasswordService;

    public ExpenseFlowService(
            OperatorRepository operatorRepository,
            CostCenterRepository costCenterRepository,
            ExpenseClaimRepository expenseClaimRepository,
            JwtPasswordService jwtPasswordService
    ) {
        this.operatorRepository = operatorRepository;
        this.costCenterRepository = costCenterRepository;
        this.expenseClaimRepository = expenseClaimRepository;
        this.jwtPasswordService = jwtPasswordService;
    }

    @Transactional
    public AuthOperatorResponse registerOperator(RegisterOperatorRequest req) {
        if (operatorRepository.existsByEmail(req.email())) {
            throw new DomainException(HttpStatus.CONFLICT, "DUPLICATE_OPERATOR", "DB_CONSTRAINT",
                    "Operator email already exists");
        }
        String passwordHash = jwtPasswordService.hashPassword(req.password());
        OperatorEntity saved = operatorRepository.save(OperatorEntity.createNew(
                req.email(), req.fullName(), req.role(), req.iban(), passwordHash, Instant.now()));
        String token = jwtPasswordService.issueToken(saved.getId(), saved.getRole());
        return new AuthOperatorResponse(
                saved.getId(), saved.getEmail(), saved.getFullName(), saved.getRole(), token);
    }

    @Transactional(readOnly = true)
    public AuthOperatorResponse login(LoginRequest req) {
        OperatorEntity operator = operatorRepository.findByEmail(req.email()).orElse(null);
        if (operator == null) {
            jwtPasswordService.verifyDummy(req.password());
            throw invalidCredentials();
        }
        if (!jwtPasswordService.verifyPassword(req.password(), operator.getPasswordHash())) {
            throw invalidCredentials();
        }
        String token = jwtPasswordService.issueToken(operator.getId(), operator.getRole());
        return new AuthOperatorResponse(
                operator.getId(), operator.getEmail(), operator.getFullName(), operator.getRole(), token);
    }

    @Transactional
    public CostCenterResponse createCostCenter(CreateCostCenterRequest req, AuthenticatedOperator actor) {
        requireApprover(actor);
        if (costCenterRepository.existsByCode(req.code())) {
            throw new DomainException(HttpStatus.CONFLICT, "DUPLICATE_COST_CENTER", "DB_CONSTRAINT",
                    "Cost center code already exists");
        }
        boolean active = req.active() == null || req.active();
        CostCenterEntity saved = costCenterRepository.save(CostCenterEntity.createNew(
                req.code(), req.name(), req.maxClaimCents(), active, Instant.now()));
        return toCostCenterResponse(saved);
    }

    @Transactional(readOnly = true)
    public PageResponse<CostCenterResponse> listCostCenters(Boolean active, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Order.asc("code"), Sort.Order.asc("id")));
        Page<CostCenterEntity> result = active == null
                ? costCenterRepository.findAll(pageable)
                : costCenterRepository.findByActive(active, pageable);
        return toPageResponse(result.map(this::toCostCenterResponse));
    }

    @Transactional
    public ExpenseClaimResponse createClaim(CreateClaimRequest req, AuthenticatedOperator actor) {
        CostCenterEntity cc = costCenterRepository.findByCode(req.costCenterCode())
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "COST_CENTER_NOT_FOUND", "NOT_FOUND",
                        "Cost center not found"));
        if (!cc.isActive()) {
            throw new DomainException(HttpStatus.CONFLICT, "INACTIVE_COST_CENTER", "INVARIANT",
                    "Cost center is inactive");
        }
        if (req.amountCents() > cc.getMaxClaimCents()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_CONTENT, "EXCEEDS_COST_CENTER_CAP", "INVARIANT",
                    "Claim amount exceeds cost center cap");
        }
        int reimbursableCents = computeReimbursableCents(req.category(), req.amountCents());
        ExpenseClaimEntity saved = expenseClaimRepository.save(ExpenseClaimEntity.createDraft(
                actor.id(), cc.getId(), cc.getCode(), req.title(), req.category(),
                req.amountCents(), reimbursableCents, Instant.now()));
        return toClaimResponse(saved);
    }

    @Transactional(readOnly = true)
    public PageResponse<ExpenseClaimResponse> listClaims(
            ClaimStatus status,
            String costCenterCode,
            UUID claimantId,
            int page,
            int size
    ) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id")));
        Specification<ExpenseClaimEntity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (costCenterCode != null) {
                predicates.add(cb.equal(root.get("costCenterCode"), costCenterCode));
            }
            if (claimantId != null) {
                predicates.add(cb.equal(root.get("claimantId"), claimantId));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
        return toPageResponse(expenseClaimRepository.findAll(spec, pageable).map(this::toClaimResponse));
    }

    @Transactional(readOnly = true)
    public ExpenseClaimResponse getClaim(UUID id) {
        return toClaimResponse(findClaimOrThrow(id));
    }

    @Transactional
    public ExpenseClaimResponse updateClaim(UUID id, UpdateClaimRequest req, AuthenticatedOperator actor) {
        ExpenseClaimEntity cur = findClaimOrThrow(id);
        requireOwner(cur, actor, "Only the claimant can edit this claim");
        if (cur.getStatus() != ClaimStatus.DRAFT) {
            throw new DomainException(HttpStatus.CONFLICT, "CLAIM_NOT_EDITABLE", "INVARIANT",
                    "Only DRAFT claims can be edited");
        }
        CostCenterEntity cc = costCenterRepository.findById(cur.getCostCenterId())
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "COST_CENTER_NOT_FOUND", "NOT_FOUND",
                        "Cost center not found"));
        if (req.amountCents() > cc.getMaxClaimCents()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_CONTENT, "EXCEEDS_COST_CENTER_CAP", "INVARIANT",
                    "Claim amount exceeds cost center cap");
        }
        if (cur.getVersion() != req.expectedVersion()) {
            throw optimisticConflict();
        }
        int reimbursableCents = computeReimbursableCents(req.category(), req.amountCents());
        int updated = expenseClaimRepository.updateDraftWithOptimisticLock(
                id, req.title(), req.category(), req.amountCents(), reimbursableCents, Instant.now(),
                ClaimStatus.DRAFT, req.expectedVersion());
        if (updated == 0) {
            throw optimisticConflict();
        }
        return toClaimResponse(findClaimOrThrow(id));
    }

    @Transactional
    public ExpenseClaimResponse submitClaim(UUID id, SubmitClaimRequest req, AuthenticatedOperator actor) {
        ExpenseClaimEntity cur = findClaimOrThrow(id);
        requireOwner(cur, actor, "Only the claimant can submit this claim");
        if (cur.getStatus() != ClaimStatus.DRAFT) {
            throw new DomainException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION", "INVARIANT",
                    "Only DRAFT claims can be submitted");
        }
        if (cur.getVersion() != req.expectedVersion()) {
            throw optimisticConflict();
        }
        int updated = expenseClaimRepository.submitWithOptimisticLock(
                id, ClaimStatus.SUBMITTED, Instant.now(), ClaimStatus.DRAFT, req.expectedVersion());
        if (updated == 0) {
            throw optimisticConflict();
        }
        return toClaimResponse(findClaimOrThrow(id));
    }

    @Transactional
    public ExpenseClaimResponse decideClaim(UUID id, DecideClaimRequest req, AuthenticatedOperator actor) {
        requireApprover(actor);
        ExpenseClaimEntity cur = findClaimOrThrow(id);
        if (cur.getClaimantId().equals(actor.id())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN", "SECURITY",
                    "Self-approval is forbidden");
        }
        if (cur.getStatus() != ClaimStatus.SUBMITTED) {
            throw new DomainException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION", "INVARIANT",
                    "Only SUBMITTED claims can be decided");
        }
        if (cur.getVersion() != req.expectedVersion()) {
            throw optimisticConflict();
        }
        ClaimStatus nextStatus = req.action() == DecisionAction.APPROVE
                ? ClaimStatus.APPROVED
                : ClaimStatus.REJECTED;
        int updated = expenseClaimRepository.decideWithOptimisticLock(
                id, nextStatus, actor.id(), req.decisionNote(), Instant.now(),
                ClaimStatus.SUBMITTED, req.expectedVersion());
        if (updated == 0) {
            throw optimisticConflict();
        }
        return toClaimResponse(findClaimOrThrow(id));
    }

    @Transactional(readOnly = true)
    public ExpenseClaimResponse prepareVoucherClaim(UUID id) {
        ExpenseClaimEntity cur = findClaimOrThrow(id);
        if (cur.getStatus() != ClaimStatus.APPROVED) {
            throw new DomainException(HttpStatus.CONFLICT, "CLAIM_NOT_APPROVED", "INVARIANT",
                    "Claim must be APPROVED before issuing voucher");
        }
        if (cur.isVoucherIssued()) {
            throw voucherAlreadyIssued();
        }
        return new ExpenseClaimResponse(
                cur.getId(), cur.getClaimantId(), cur.getCostCenterId(), cur.getCostCenterCode(),
                cur.getTitle(), cur.getCategory(), cur.getAmountCents(), cur.getReimbursableCents(),
                cur.getStatus(), cur.getApproverId(), cur.getDecisionNote(), cur.getVersion(),
                true, cur.getCreatedAt(), cur.getUpdatedAt());
    }

    @Transactional
    public void markVoucherIssued(UUID id) {
        int updated = expenseClaimRepository.markVoucherIssued(id, ClaimStatus.APPROVED, Instant.now());
        if (updated == 0) {
            throw voucherAlreadyIssued();
        }
    }

    private ExpenseClaimEntity findClaimOrThrow(UUID id) {
        return expenseClaimRepository.findById(id)
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "CLAIM_NOT_FOUND", "NOT_FOUND",
                        "Expense claim not found"));
    }

    private void requireApprover(AuthenticatedOperator actor) {
        if (actor.role() != OperatorRole.APPROVER) {
            throw new DomainException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "SECURITY",
                    "Approver role required");
        }
    }

    private void requireOwner(ExpenseClaimEntity claim, AuthenticatedOperator actor, String message) {
        if (!claim.getClaimantId().equals(actor.id())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "FORBIDDEN_NOT_OWNER", "SECURITY", message);
        }
    }

    private CostCenterResponse toCostCenterResponse(CostCenterEntity cc) {
        return new CostCenterResponse(
                cc.getId(), cc.getCode(), cc.getName(), cc.getMaxClaimCents(), cc.isActive(), cc.getCreatedAt());
    }

    private int computeReimbursableCents(ExpenseCategory category, long amountCents) {
        if (category == ExpenseCategory.MEALS) {
            return amountCents > 500L ? Math.toIntExact(amountCents - 500L) : 0;
        }
        return Math.toIntExact(amountCents);
    }

    private ExpenseClaimResponse toClaimResponse(ExpenseClaimEntity c) {
        return new ExpenseClaimResponse(
                c.getId(), c.getClaimantId(), c.getCostCenterId(), c.getCostCenterCode(),
                c.getTitle(), c.getCategory(), c.getAmountCents(), c.getReimbursableCents(), c.getStatus(),
                c.getApproverId(), c.getDecisionNote(), c.getVersion(), c.isVoucherIssued(),
                c.getCreatedAt(), c.getUpdatedAt());
    }

    private <T> PageResponse<T> toPageResponse(Page<T> page) {
        long totalItems = page.getTotalElements();
        int totalPages = totalItems == 0 ? 0 : page.getTotalPages();
        return new PageResponse<>(page.getContent(), page.getNumber(), page.getSize(), totalItems, totalPages);
    }

    private static DomainException invalidCredentials() {
        return new DomainException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "SECURITY",
                "Invalid email or password");
    }

    private static DomainException optimisticConflict() {
        return new DomainException(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY",
                "Optimistic lock conflict");
    }

    private static DomainException voucherAlreadyIssued() {
        return new DomainException(HttpStatus.CONFLICT, "VOUCHER_ALREADY_ISSUED", "INVARIANT",
                "Voucher already issued for this claim");
    }
}
