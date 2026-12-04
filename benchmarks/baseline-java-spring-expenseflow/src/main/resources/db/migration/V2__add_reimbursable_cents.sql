ALTER TABLE expense_claims
    ADD COLUMN reimbursable_cents INTEGER NOT NULL DEFAULT 0;

ALTER TABLE expense_claims
    ADD CONSTRAINT ck_claims_reimbursable
        CHECK (reimbursable_cents >= 0 AND reimbursable_cents <= amount_cents);
