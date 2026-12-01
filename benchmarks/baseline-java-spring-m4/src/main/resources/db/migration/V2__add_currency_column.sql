-- Rosetta Bench-01 M4 Maintenance Migration (MNT-1: Validated currency field)
-- Compatible with H2 (MODE=PostgreSQL) and PostgreSQL 15+

ALTER TABLE records ADD COLUMN currency VARCHAR(3) NOT NULL DEFAULT 'EUR';
ALTER TABLE records ADD CONSTRAINT ck_records_currency CHECK (currency IN ('EUR', 'USD', 'GBP'));
