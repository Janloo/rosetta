CREATE TABLE IF NOT EXISTS operators (
    id TEXT PRIMARY KEY,
    email TEXT NOT NULL UNIQUE,
    full_name TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('EMPLOYEE', 'APPROVER')),
    iban TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS cost_centers (
    id TEXT PRIMARY KEY,
    code TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    max_claim_cents INTEGER NOT NULL CHECK (max_claim_cents BETWEEN 100 AND 10000000),
    active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS expense_claims (
    id TEXT PRIMARY KEY,
    claimant_id TEXT NOT NULL REFERENCES operators(id),
    cost_center_id TEXT NOT NULL REFERENCES cost_centers(id),
    cost_center_code TEXT NOT NULL,
    title TEXT NOT NULL,
    category TEXT NOT NULL CHECK (category IN ('TRAVEL', 'MEALS', 'LODGING', 'HARDWARE', 'TRAINING')),
    amount_cents INTEGER NOT NULL CHECK (amount_cents BETWEEN 1 AND 10000000),
    reimbursable_cents INTEGER NOT NULL DEFAULT 0 CHECK (reimbursable_cents >= 0 AND reimbursable_cents <= amount_cents),
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED')),
    approver_id TEXT NULL REFERENCES operators(id),
    decision_note TEXT NULL,
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    voucher_issued INTEGER NOT NULL DEFAULT 0 CHECK (voucher_issued IN (0, 1)),
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_cost_centers_active_code ON cost_centers(active, code, id);
CREATE INDEX IF NOT EXISTS idx_expense_claims_created_at ON expense_claims(created_at DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_expense_claims_filters ON expense_claims(status, cost_center_code, claimant_id);
