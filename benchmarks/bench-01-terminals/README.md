# Rosetta Bench-01 Black-Box Terminals (`bench-01-terminals`)

Implementation-agnostic **"Human at the Terminals"** ("ai morsetti") verification workbench, JDBC/filesystem verifiers, and fault-injection harnesses for **Rosetta Bench-01**.

Every Bench-01 implementation (`baseline-java-spring`, `bench-01-rosetta`, or any future stack) must satisfy the exact same external contracts without any stack-specific test code:
- **HTTP & OpenAPI 3.1 ("Zero-any")**: [`spec/bench-01-openapi.yaml`](spec/bench-01-openapi.yaml)
- **Relational Schema & Constraints (H2 PostgreSQL mode / PostgreSQL 15+)**: [`spec/schema.sql`](spec/schema.sql)
- **Failure Policy Matrix**: [`spec/failure-matrix.json`](spec/failure-matrix.json)
- **Fault Catalog**: [`faults/fault-catalog.json`](faults/fault-catalog.json)

---

## Directory Layout

- `spec/` — Frozen input contracts (`bench-01-openapi.yaml`, `schema.sql`, `failure-matrix.json`, `maintenance-tasks.md`).
- `suite/` — Black-box HTTP + DB + FS verification harness:
  - `DbProbe.java` — Single-file JDBC probe (`query` / `exec`) supporting typed parameter prefixes (`str:`, `int:`, `long:`, `num:`, `bool:`, `ts:`, `null:`).
  - `db-verifier.mjs` — Auto-discovers H2/PostgreSQL JDBC driver JARs and queries/seeds/clears `records` independently of the SUT.
  - `openapi-validator.mjs` — Strict Ajv 2020-12 validator (`assertSchema`) and recursive Zero-any OpenAPI contract auditor (`auditOpenApiZeroAny`).
  - `fs-verifier.mjs` — Verifies exported JSON byte count (`bytesWritten`), schema conformance (`ExportedRecordFile`), DB parity, and zero `*.tmp` residue (`assertZeroTmpFiles`).
  - `tests/01..07*.test.mjs` — End-to-end black-box test suites covering all 6 `/records` endpoints, `/health`, and live `/v3/api-docs`.
  - `run-blackbox.mjs` — Executes all 7 suites and emits `bench-out/blackbox-result.json`.
  - `run-target.mjs` — Boots a target on an ephemeral port with isolated temp H2 DB and export directory, runs black-box + fault suites, and cleans temporary runtime artifacts.
- `faults/` — Real external fault-injection harness (`FLT-1`, `FLT-2`, `FLT-3`) emitting `bench-out/faults-result.json` with server log diagnostic metrics (`logBytes`, `logLineCount`, `diagnosticSnippet`).

---

## Prerequisites

- **Node.js `>= 24`** (ESM) with dependencies installed (`npm install` in `benchmarks/bench-01-terminals`).
- **Java `>= 21`** (`java` on `PATH` or `JAVA_HOME`).
- An H2 (or PostgreSQL) JDBC driver JAR in Gradle/Maven local caches, or explicitly set via `BENCH01_JDBC_DRIVER_JAR`.

---

## Running Against a Target

### 1. Automated End-to-End Target Runner

Boots the target JAR on a dynamic localhost port with an isolated H2 database and export directory, runs both the 7 black-box suites and the 3 fault-injection scenarios, and writes reports to `../../bench-out/`:

```powershell
cd benchmarks/bench-01-terminals
npm run verify:baseline-java
# or explicitly:
node suite/run-target.mjs --target baseline-java-spring
```

### 2. Running Black-Box & Fault Suites Against an Already-Running Server

Export the terminal environment variables and run `test:blackbox` / `test:faults`:

```powershell
$env:BENCH01_BASE_URL = "http://127.0.0.1:8080"
$env:BENCH01_DB_URL = "jdbc:h2:file:C:/temp/bench01/db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE"
$env:BENCH01_DB_USER = "sa"
$env:BENCH01_DB_PASSWORD = ""
$env:BENCH01_EXPORT_DIR = "C:/temp/bench01/exports"
$env:BENCH01_SERVER_LOG = "C:/temp/bench01/server.log" # optional; captures diagnostic log deltas per fault

npm run test:blackbox
npm run test:faults
```

### 3. Direct JDBC Probe Invocation (`DbProbe.java`)

```bash
java -cp /path/to/h2.jar suite/DbProbe.java \
  "jdbc:h2:file:/tmp/bench01;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE" \
  sa "" query "SELECT id, code, status, version FROM records"
```

> **Windows PowerShell note**: PowerShell strips bare `""` arguments when calling native `.exe` programs. Use `--%` (`java --% -cp ... sa "" query "..."`) or invoke via Node `execFile`/`execFileSync` (used internally by `db-verifier.mjs`).
