CREATE TABLE operators (
    id            UUID                     PRIMARY KEY,
    email         VARCHAR(120)             NOT NULL,
    full_name     VARCHAR(80)              NOT NULL,
    role          VARCHAR(16)              NOT NULL,
    iban          VARCHAR(34)              NOT NULL,
    password_hash VARCHAR(255)             NOT NULL,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_operators_email UNIQUE (email),
    CONSTRAINT ck_operators_role  CHECK (role IN ('EMPLOYEE', 'APPROVER'))
);

CREATE TABLE cost_centers (
    id              UUID                     PRIMARY KEY,
    code            VARCHAR(24)              NOT NULL,
    name            VARCHAR(100)             NOT NULL,
    max_claim_cents BIGINT                   NOT NULL,
    active          BOOLEAN                  NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_cost_centers_code UNIQUE (code),
    CONSTRAINT ck_cost_centers_cap  CHECK (max_claim_cents >= 100 AND max_claim_cents <= 10000000)
);

CREATE TABLE expense_claims (
    id               UUID                     PRIMARY KEY,
    claimant_id      UUID                     NOT NULL,
    cost_center_id   UUID                     NOT NULL,
    cost_center_code VARCHAR(24)              NOT NULL,
    title            VARCHAR(140)             NOT NULL,
    category         VARCHAR(16)              NOT NULL,
    amount_cents     BIGINT                   NOT NULL,
    status           VARCHAR(16)              NOT NULL DEFAULT 'DRAFT',
    approver_id      UUID,
    decision_note    VARCHAR(300),
    version          BIGINT                   NOT NULL DEFAULT 1,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_claims_claimant    FOREIGN KEY (claimant_id)    REFERENCES operators (id),
    CONSTRAINT fk_claims_cost_center FOREIGN KEY (cost_center_id) REFERENCES cost_centers (id),
    CONSTRAINT fk_claims_approver    FOREIGN KEY (approver_id)    REFERENCES operators (id),
    CONSTRAINT ck_claims_amount      CHECK (amount_cents >= 1 AND amount_cents <= 10000000),
    CONSTRAINT ck_claims_version     CHECK (version >= 1),
    CONSTRAINT ck_claims_status      CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED')),
    CONSTRAINT ck_claims_category    CHECK (category IN ('TRAVEL', 'MEALS', 'LODGING', 'HARDWARE', 'TRAINING'))
);

CREATE INDEX idx_cost_centers_code_id ON cost_centers (code ASC, id ASC);
CREATE INDEX idx_expense_claims_created_id ON expense_claims (created_at DESC, id ASC);
CREATE INDEX idx_expense_claims_claimant ON expense_claims (claimant_id);
CREATE INDEX idx_expense_claims_status ON expense_claims (status);
