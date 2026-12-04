# Piano & Specifica Formale Milestone M7 (`Bench-02: ExpenseFlow`) — Confronto Out-of-Sample `Java 21` vs `Python 3.14` vs `Rosetta v0.2`

- **Progetto**: `Rosetta` — Validazione Sperimentale Out-of-Sample Multi-Linguaggio (`M7`)
- **Applicazione Benchmark**: `Bench-02: ExpenseFlow` (Gestione Note Spese Aziendali, Cap Centro di Costo, Workflow Approvativo & Emissione Voucher Atomico)
- **Data congelamento specifica**: `2026-12-02`
- **Stato**: `Pronto per Esecuzione in Nuovo Context`

---

## 1. Obiettivo Scientifico & Regole di Imparzialità ("Fairness Rules")

L'esperimento **M7 (`Bench-02: ExpenseFlow`)** risponde a due domande chiave che vanno oltre i benchmark M1–M6 (`Bench-01` e `RealWorld Conduit`):

1. **Generalizzazione Out-of-Sample ("Zero-Touch Compiler Freeze")**: Rosetta `v0.2` riesce a implementare, evolvere e verificare formalmente un dominio applicativo completamente nuovo **senza modificare una singola riga del compilatore o del runtime** (`compiler/`, `runtime-jvm/` e `wasm-host-runner.mjs` restano **100% congelati**, verificati con `git diff` vuoto)?
2. **Confronto ad Armi Pari contro Python oltre a Java**: quanto vantaggio conserva Rosetta `v0.2` (su **Target #1 JVM** e **Target #2 WASM/WIT**) non solo contro uno stack enterprise verboso (**Java 21 + Spring Boot 4.2.0**), ma anche contro lo sfidante moderno più conciso del mercato (**Python 3.14 + FastAPI + Pydantic v2 + SQLite**)?

### Vincoli Metodologici Tassativi
- **Zero-Touch su Rosetta Core**: vietato modificare qualsiasi file in `compiler/`, `runtime-jvm/` o `benchmarks/bench-01-terminals/suite-m5/wasm-host-runner.mjs`. Rosetta va usata esclusivamente scrivendo `.ros`, `.sql`, `rosetta.toml` e patch `.ndjson` dentro `examples/expenseflow-rosetta/` e `examples/expenseflow-rosetta-v2/`.
- **Idiomaticità Onesta delle Baseline**:
  - **Java 21 / Spring Boot 4.2.0** (`benchmarks/baseline-java-spring-expenseflow/`): codice pulito e conciso con `record` Java, Jakarta Bean Validation, Spring Data JDBC / JPA su H2 (PostgreSQL mode) e `@RestControllerAdvice` — zero classi ridondanti artificiali.
  - **Python 3.14 / FastAPI + Pydantic v2 + SQLite** (`benchmarks/baseline-python-fastapi-expenseflow/`): codice Python idiomatico, asciutto e ben strutturato (`FastAPI`, `Pydantic v2` con `Field(...)`, `sqlite3` con transazioni esplicite, `hmac`/`hashlib` per JWT/PBKDF2, servito da `uvicorn`), invocato su Windows tramite launcher `py` (`py -m venv .venv`).
- **Unico Giudice Black-Box Esterno ("Human at the Terminals")**: tutte e **4 le istanze runtime** (`java-spring`, `python-fastapi`, `rosetta-jvm`, `rosetta-wasm`) devono superare **al 100% la medesima suite esterna** `benchmarks/bench-02-expenseflow/run-blackbox-bench02.mjs` senza alcuna modifica ai test per adattarsi allo stack.
- **Tre Tokenizer Reali**: tutte le misure di codice, contesto, patch e diagnostica sono registrate su `o200k_base`, `cl100k_base` e `gemma_sentencepiece`.

---

## 2. Specifica Funzionale & Contratto Dati `ExpenseFlow v1`

### 2.1 Enumerazioni e Regole di Dominio

- `OperatorRole`: `EMPLOYEE` | `APPROVER`
- `ExpenseCategory`: `TRAVEL` | `MEALS` | `LODGING` | `HARDWARE` | `TRAINING`
- `ClaimStatus`: `DRAFT` | `SUBMITTED` | `APPROVED` | `REJECTED`
- `DecisionAction`: `APPROVE` | `REJECT`
- Tutti gli importi monetari sono espressi in **centesimi interi (`int`)** (`amountCents`, `maxClaimCents`) per garantire esattezza contabile e identità JSON assoluta tra Java, Python e WebAssembly.

### 2.2 Schema Relazionale (`schema.sql` — `v1`)

1. **`operators`** (`@table("operators")`):
   - `id`: `UUID PRIMARY KEY`
   - `email`: `VARCHAR(120) NOT NULL UNIQUE` (`@pii`, regex `^[^@\s]+@[^@\s]+\.[^@\s]+$`, len `3..120`)
   - `full_name`: `VARCHAR(80) NOT NULL` (`@pii`, len `1..80`, non-blank)
   - `role`: `VARCHAR(16) NOT NULL` (`OperatorRole`)
   - `iban`: `VARCHAR(34) NOT NULL` (`@sensitive`, regex `^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$`, len `15..34` — **mai esposto nei payload d'errore o URL**)
   - `password_hash`: `VARCHAR(255) NOT NULL` (`@secret`, len `1..255`)
   - `created_at`: `TIMESTAMP WITH TIME ZONE NOT NULL`

2. **`cost_centers`** (`@table("cost_centers")`):
   - `id`: `UUID PRIMARY KEY`
   - `code`: `VARCHAR(24) NOT NULL UNIQUE` (regex `^[A-Z0-9-]+$`, len `2..24`, es. `"ENG-2026"`)
   - `name`: `VARCHAR(100) NOT NULL` (len `1..100`, non-blank)
   - `max_claim_cents`: `BIGINT NOT NULL` (`int(100..10000000)` — tetto per singola nota spese)
   - `active`: `BOOLEAN NOT NULL DEFAULT TRUE`
   - `created_at`: `TIMESTAMP WITH TIME ZONE NOT NULL`

3. **`expense_claims`** (`@table("expense_claims")`):
   - `id`: `UUID PRIMARY KEY`
   - `claimant_id`: `UUID NOT NULL REFERENCES operators(id)`
   - `cost_center_id`: `UUID NOT NULL REFERENCES cost_centers(id)`
   - `cost_center_code`: `VARCHAR(24) NOT NULL`
   - `title`: `VARCHAR(140) NOT NULL` (len `1..140`, non-blank)
   - `category`: `VARCHAR(16) NOT NULL` (`ExpenseCategory`)
   - `amount_cents`: `BIGINT NOT NULL` (`int(1..10000000)`)
   - `status`: `VARCHAR(16) NOT NULL DEFAULT 'DRAFT'` (`ClaimStatus`)
   - `approver_id`: `UUID NULL` (`opt[uuid]`)
   - `decision_note`: `VARCHAR(300) NULL` (`opt[str(1..300)]`)
   - `version`: `BIGINT NOT NULL DEFAULT 1` (`int(>=1)`, optimistic lock)
   - `created_at`: `TIMESTAMP WITH TIME ZONE NOT NULL`
   - `updated_at`: `TIMESTAMP WITH TIME ZONE NOT NULL`

### 2.3 Contratto dei `10 + 1` Endpoint REST (`v1`)

 Autenticazione tramite header `Authorization: Bearer <jwt>` (o `Token <jwt>`). Busta errori standard Rosetta/Bench (`{code, category, message, violations, path, timestamp}`).

| # | Metodo & Path | Auth | Comportamento, Guardie & Codici HTTP Attesi |
|---:|---|---|---|
| `0` | `GET /health` | Pubblico | `200 {"status": "UP"}` |
| `1` | `POST /api/operators` | Pubblico | Body `{email, fullName, role, iban, password}` (`password` len `8..128`). Crea operatore e ritorna `201 {id, email, fullName, role, token}` (**senza** `iban` né `passwordHash`). `409 DUPLICATE_OPERATOR` se email duplicata; `422 VALIDATION_ERROR` se input invalido; `400 BAD_REQUEST` se JSON malformato. |
| `2` | `POST /api/auth/login` | Pubblico | Body `{email, password}`. Verifica credenziali e ritorna `200 {id, email, fullName, role, token}` o `401 INVALID_CREDENTIALS`. |
| `3` | `POST /api/cost-centers` | JWT (`APPROVER`) | Body `{code, name, maxClaimCents}`. Se l'operatore autenticato non ha `role == APPROVER` ritorna `403 FORBIDDEN_ROLE`. Altrimenti inserisce con `active = true` e ritorna `201 CostCenter` (`409 DUPLICATE_COST_CENTER` su `code` duplicato). |
| `4` | `GET /api/cost-centers` | JWT | Query `{active?: bool, page: int=0, size: int=20}`. Ritorna `200 Page<CostCenter>` ordinata per `code ASC, id ASC`. |
| `5` | `POST /api/claims` | JWT | Body `{costCenterCode, title, category, amountCents}`. Cerca `cost_centers` per `code` (`404 COST_CENTER_NOT_FOUND`), verifica `cc.active == true` (`409 INACTIVE_COST_CENTER`) e `amountCents <= cc.maxClaimCents` (`422 EXCEEDS_COST_CENTER_CAP`). Inserisce in `DRAFT` (`version = 1`) e ritorna `201 ExpenseClaim`. |
| `6` | `GET /api/claims` | JWT | Query `{status?: ClaimStatus, costCenterCode?: str, claimantId?: uuid, page: int=0, size: int=20}`. Ritorna `200 Page<ExpenseClaim>` ordinata per `created_at DESC, id ASC`. |
| `7` | `GET /api/claims/{id}` | JWT | Ritorna `200 ExpenseClaim` o `404 CLAIM_NOT_FOUND`. |
| `8` | `PUT /api/claims/{id}` | JWT (Owner) | Body `{title, category, amountCents, expectedVersion}`. Verifica `cur.claimantId == uid` (`403 FORBIDDEN_NOT_OWNER`), **`cur.status == DRAFT`** (`409 CLAIM_NOT_EDITABLE`), e `amountCents <= cc.maxClaimCents` (`422 EXCEEDS_COST_CENTER_CAP`). Aggiorna con `updateOptimistic` (`409 OPTIMISTIC_LOCK_CONFLICT` se versione obsoleta) e ritorna `200 ExpenseClaim` (`version + 1`). |
| `9` | `POST /api/claims/{id}/submit` | JWT (Owner) | Body `{expectedVersion}`. Verifica `cur.claimantId == uid` (`403 FORBIDDEN_NOT_OWNER`) e **`cur.status == DRAFT`** (`409 INVALID_STATE_TRANSITION`). Transiziona a `SUBMITTED` via `updateOptimistic` e ritorna `200 ExpenseClaim`. |
| `10` | `POST /api/claims/{id}/decide` | JWT (`APPROVER`) | Body `{action: APPROVE|REJECT, decisionNote: str(1..300), expectedVersion}`. Verifica `actor.role == APPROVER` (`403 FORBIDDEN_ROLE`), **divieto di auto-approvazione `uid != cur.claimantId`** (`403 SELF_APPROVAL_FORBIDDEN`) e **`cur.status == SUBMITTED`** (`409 INVALID_STATE_TRANSITION`). Transiziona a `APPROVED` o `REJECTED` salvando `approverId = Some(uid)` e `decisionNote = Some(...)`, ritorna `200 ExpenseClaim`. |
| `11` | `POST /api/claims/{id}/voucher` | JWT | Nessun body obbligatorio in `v1`. Verifica **`cur.status == APPROVED`** (`409 CLAIM_NOT_APPROVED`). Scrive atomicamente su disco `voucher-{id}.json` (`Codec.toJson(cur)` + `Fs.writeAtomic`) e ritorna `200 {claimId, fileName, bytesWritten, generatedAt}` (`503 VOUCHER_IO_ERROR` su errore I/O). |

### 2.4 Invarianti Dimostrati a Compile-Time in Rosetta (`stage: "SMT"`)
Nel sorgente `expenseflow.ros`, i seguenti oracoli `inv` devono essere dimostrati `UNSAT` a compile-time da `SmtVerificationEngine` (zero costo a runtime):
- `Claim.Create`: `inv row.amountCents <= cc.maxClaimCents` e `inv row.version >= 1`
- `Claim.Update`: `inv cur.status == DRAFT` e `inv body.amountCents <= cc.maxClaimCents`
- `Claim.Submit`: `inv cur.status == DRAFT`
- `Claim.Decide`: `inv cur.status == SUBMITTED` e `inv uid != cur.claimantId`
- `Claim.Voucher`: `inv cur.status == APPROVED` e `inv bytes >= 1`

---

## 3. Protocollo Sperimentale in 3 Fasi (`v1` $\to$ `CR-1..2` $\to$ `FLT-1..2`)

### Fase A — Costruzione `v1` & Parità Black-Box a 4 Vie
1. Creazione della suite black-box `benchmarks/bench-02-expenseflow/run-blackbox-bench02.mjs` (`v1`: registrazione, login, RBAC centro di costo, cap superato `422`, ciclo completo `DRAFT -> edit -> SUBMITTED -> self-approval 403 -> APPROVER decide -> edit bloccata 409 -> optimistic lock 409 -> voucher atomico su disco`, JSON malformato `400`, zero leak `iban`/`passwordHash`).
2. Implementazione e verifica su:
   - `benchmarks/baseline-java-spring-expenseflow/` (Java 21 + Spring Boot 4.2.0)
   - `benchmarks/baseline-python-fastapi-expenseflow/` (Python 3.14 + FastAPI + Pydantic v2 + SQLite)
   - `examples/expenseflow-rosetta/` compilato sia su **Target #1 JVM (`jvm:21`)** sia su **Target #2 WASM (`wasm:wit`)**
3. Misura di: file, LOC, token su 3 tokenizer, iterazioni fino al verde (`R`), cold boot (`ms`), tempo suite black-box (`ms`), dimensione artefatto e tempo suite unitaria in-memory (`TestPure` vs `pytest` vs JUnit).

### Fase B — 2 Change Request Evolutive (`CR-1` & `CR-2`)
Applicazione delle stesse 2 CR ai 3 linguaggi (usando patch atomiche `.ndjson` + `rosettac slice` per Rosetta e diff unificati per Python e Java), misurando **Contesto Letto ($T_{\text{ctx}}$)** e **Output Modifica ($T_{\text{edit}}$)**:

- **`CR-1` — Franchigia Categoriale & Rimborso Netto (`reimbursableCents`)**:
  - Aggiungere `reimbursable_cents BIGINT NOT NULL DEFAULT 0` a `expense_claims`.
  - Regola: per `category == MEALS`, si applica una franchigia fissa di `500` cent (`if amountCents > 500 then amountCents - 500 else 0`); per tutte le altre categorie `reimbursableCents = amountCents`. Ricalcolato sia in `POST /api/claims` sia in `PUT /api/claims/{id}`.
  - Invariante SMT in Rosetta: `inv reimbursableCents >= 0 && reimbursableCents <= body.amountCents`.
- **`CR-2` — Voucher Multi-Formato (`JSON | CSV`) + `checksumSha256` + Guard Anti-Duplicato (`voucherIssued`)**:
  - Aggiungere `voucher_issued BOOLEAN NOT NULL DEFAULT FALSE` a `expense_claims`.
  - `POST /api/claims/{id}/voucher` accetta body opzionale `{format?: "JSON" | "CSV"}` (default `JSON`), rifiuta con `409 VOUCHER_ALREADY_ISSUED` se `cur.voucherIssued == true` (invariante SMT `inv !cur.voucherIssued`), genera `voucher-{id}.json` o `voucher-{id}.csv` (`Codec.toCsv`), marca `voucherIssued = true` e restituisce `{claimId, format, fileName, bytesWritten, checksumSha256, generatedAt}` verificato bit-a-bit su disco.

### Fase C — 2 Prove di Fault Injection & Riparazione (`FLT-1` & `FLT-2`)
Misura dei token diagnostici ($T_{\text{diag}}$), contesto di localizzazione ($T_{\text{ctx}}$), patch di fix ($T_{\text{fix}}$), assenza di leak PII (`email`/`iban`) nei log e tempo di riproduzione del fault:

- **`FLT-1` (Vincolo SQL Esterno `CHECK` su `expense_claims` + Tentativo con PII/IBAN)**: iniezione a caldo di `CHECK (category <> 'TRAINING' OR amount_cents <= 200000)` sul DB con invio di claim `TRAINING` da `250000` cent; confronto tra stacktrace Spring Boot, traceback FastAPI/SQLite e `UnifiedDiagnosticEnvelope` + `ReplayCapsule` Rosetta, seguito dalla patch che mappa `Check(c)` a `422 POLICY_CHECK_VIOLATION`.
- **`FLT-2` (Errore I/O Filesystem su `POST /api/claims/{id}/voucher`)**: simulazione di errore scrittura nella directory voucher (o misrouting iniziale del ramo `FsIo` / `OSError` / `IOException`) e verifica della riparazione a `503 VOUCHER_IO_ERROR` senza file temporanei orfani.

---

## 4. Struttura Directory Target & Deliverables M7

```text
rosetta/
├── benchmarks/
│   ├── bench-02-expenseflow/                  # Spec OpenAPI, schema.sql, suite black-box v1+v2, fault runner, script metriche M7
│   ├── baseline-java-spring-expenseflow/      # Baseline #1: Java 21 / Spring Boot 4.2.0 (v1 -> v2)
│   └── baseline-python-fastapi-expenseflow/   # Baseline #2: Python 3.14 / FastAPI + Pydantic v2 + SQLite (v1 -> v2)
├── examples/
│   ├── expenseflow-rosetta/                   # Rosetta v0.2 (v1)
│   └── expenseflow-rosetta-v2/                # Rosetta v0.2 (post CR-1 & CR-2 + patches/*.ndjson)
└── docs/
    └── analisi/
        ├── 06-piano-bench02-expenseflow-polyglot-m7.md   # Questo documento di specifica congelata
        └── 07-report-empirico-m7-java-python-rosetta.md  # Report finale comparativo a 3 linguaggi / 4 runtime
```
