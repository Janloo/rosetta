-- Rosetta Bench-02: ExpenseFlow Portable Relational Schema (v2: CR-1 & CR-2)
-- Compatible with H2 (MODE=PostgreSQL), PostgreSQL 15+, and SQLite 3

CREATE TABLE IF NOT EXISTS operators (
    id            VARCHAR(36)  NOT NULL,
    email         VARCHAR(120) NOT NULL,
    full_name     VARCHAR(80)  NOT NULL,
    role          VARCHAR(16)  NOT NULL,
    iban          VARCHAR(34)  NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_operators       PRIMARY KEY (id),
    CONSTRAINT uq_operators_email UNIQUE (email),
    CONSTRAINT ck_operators_role  CHECK (role IN ('EMPLOYEE', 'APPROVER'))
);

CREATE TABLE IF NOT EXISTS cost_centers (
    id              VARCHAR(36)  NOT NULL,
    code            VARCHAR(24)  NOT NULL,
    name            VARCHAR(100) NOT NULL,
    max_claim_cents INTEGER      NOT NULL,
    active          BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_cost_centers      PRIMARY KEY (id),
    CONSTRAINT uq_cost_centers_code UNIQUE (code),
    CONSTRAINT ck_cost_centers_cap  CHECK (max_claim_cents >= 100 AND max_claim_cents <= 10000000)
);

CREATE TABLE IF NOT EXISTS expense_claims (
    id                 VARCHAR(36)  NOT NULL,
    claimant_id        VARCHAR(36)  NOT NULL REFERENCES operators(id),
    cost_center_id     VARCHAR(36)  NOT NULL REFERENCES cost_centers(id),
    cost_center_code   VARCHAR(24)  NOT NULL,
    title              VARCHAR(140) NOT NULL,
    category           VARCHAR(16)  NOT NULL,
    amount_cents       INTEGER      NOT NULL,
    reimbursable_cents INTEGER      NOT NULL DEFAULT 0,
    status             VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    approver_id        VARCHAR(36),
    decision_note      VARCHAR(300),
    version            INTEGER      NOT NULL DEFAULT 1,
    voucher_issued     BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_expense_claims        PRIMARY KEY (id),
    CONSTRAINT ck_expense_claims_cat    CHECK (category IN ('TRAVEL', 'MEALS', 'LODGING', 'HARDWARE', 'TRAINING')),
    CONSTRAINT ck_expense_claims_amt    CHECK (amount_cents >= 1 AND amount_cents <= 10000000),
    CONSTRAINT ck_expense_claims_reimb  CHECK (reimbursable_cents >= 0 AND reimbursable_cents <= amount_cents),
    CONSTRAINT ck_expense_claims_status CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED')),
    CONSTRAINT ck_expense_claims_ver    CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_cost_centers_code      ON cost_centers (code ASC, id ASC);
CREATE INDEX IF NOT EXISTS idx_expense_claims_created ON expense_claims (created_at DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_expense_claims_status  ON expense_claims (status, created_at DESC, id ASC);
