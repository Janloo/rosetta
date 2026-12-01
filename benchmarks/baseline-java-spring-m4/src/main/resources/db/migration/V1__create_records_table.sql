-- Rosetta Bench-01 Portable Relational Schema (v0.1)
-- Compatible with H2 (MODE=PostgreSQL) and PostgreSQL 15+

CREATE TABLE records (
    id          VARCHAR(36)    NOT NULL,
    code        VARCHAR(32)    NOT NULL,
    title       VARCHAR(120)   NOT NULL,
    amount      DECIMAL(19, 4) NOT NULL,
    status      VARCHAR(16)    NOT NULL,
    version     INTEGER        NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_records        PRIMARY KEY (id),
    CONSTRAINT uq_records_code   UNIQUE (code),
    CONSTRAINT ck_records_amount CHECK (amount > 0),
    CONSTRAINT ck_records_status CHECK (status IN ('DRAFT', 'ACTIVE', 'ARCHIVED')),
    CONSTRAINT ck_records_ver    CHECK (version >= 1)
);

CREATE INDEX idx_records_status_created ON records (status, created_at DESC, id ASC);
