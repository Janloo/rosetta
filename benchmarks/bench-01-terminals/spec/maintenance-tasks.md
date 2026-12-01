# Bench-01 Maintenance Tasks Specification (Reserved for M4)

> **Important**: `v0.1` implementations (`baseline-java-spring` in M1 and `bench-01-rosetta` in M3) MUST NOT pre-implement `MNT-1`, `MNT-2`, or `MNT-3`. These specifications freeze the exact M4 evolution requirements to measure incremental token cost and convergence iterations fairly across stacks.

---

## `MNT-1` — Validated `currency` Field (`EUR | USD | GBP`)

- **Schema & Persistence**:
  - Add column `currency VARCHAR(3) NOT NULL DEFAULT 'EUR'` with constraint `ck_records_currency CHECK (currency IN ('EUR', 'USD', 'GBP'))`.
- **API Contract Changes**:
  - `CreateRecordRequest`: require `currency` (`EUR | USD | GBP`). Missing or invalid currency -> `422 VALIDATION_ERROR` with `fieldErrors` targeting `currency`.
  - `UpdateRecordRequest`: accept/require `currency` (`EUR | USD | GBP`).
  - `RecordResponse` & `ExportedRecordFile`: include `currency`.
- **Black-Box Verification**:
  - Reject invalid currencies (e.g. `"JPY"`, `""`, omitted) with `422`.
  - Persist and return `currency` across `POST`, `GET`, `GET /records`, `PUT`, and `POST /records/{id}/export`.

---

## `MNT-2` — Immutable `ARCHIVED` State Guard

- **Domain Rule**:
  - In `v0.1`, a record in `ARCHIVED` status may still be updated via `PUT /records/{id}` as long as `expectedVersion` matches.
  - Under `MNT-2`, once a record has status `ARCHIVED`, any `PUT /records/{id}` against it MUST be rejected without mutating the DB row.
- **Error Contract**:
  - HTTP `409 Conflict`
  - `ApiErrorResponse`: `code = "ARCHIVED_RECORD_IMMUTABLE"`, `category = "INVARIANT"` (check state invariant before mutating version).
- **Note**: Transitioning *into* `ARCHIVED` from `DRAFT` or `ACTIVE` via `PUT` MUST still succeed with `200 OK` and incremented `version`.

---

## `MNT-3` — `CSV` Export Format & `checksumSha256` Integrity Digest

- **API Contract Changes**:
  - `ExportFormat`: expand enum from `[JSON]` to `[JSON, CSV]`.
  - `ExportRecordRequest`: `{ format?: "JSON" | "CSV" }` (defaults to `"JSON"`).
  - When `format === "CSV"`:
    - Write atomically to `<BENCH01_EXPORT_DIR>/record-<id>.csv`.
    - Exact 2-line UTF-8 CSV (header + RFC-4180 escaped row):
      `id,code,title,amount,currency,status,version,createdAt,updatedAt,exportedAt`
  - `ExportRecordResponse`: add `checksumSha256` (lowercase 64-char hex SHA-256 of the exact written file bytes) for both `JSON` and `CSV`.
- **Black-Box Verification**:
  - Recompute SHA-256 of the written file on disk and assert exact match against `checksumSha256`.
  - Assert zero `.tmp` residue and `bytesWritten` equals exact file byte size.
