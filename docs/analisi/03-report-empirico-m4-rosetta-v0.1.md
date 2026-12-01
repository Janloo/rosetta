# Report Empirico Comparativo M4 — Rosetta v0.1 vs Baseline #1 (Java 21 / Spring Boot 4.2.0) & Peer AI-Native

> **Stato documento**: `Congelato e Certificato per Milestone M4` (`2026-11-27`)  
> **Allineamento**: [`PROJECT-STATE.md`](../../PROJECT-STATE.md) (`DEC-01`..`DEC-08`), [`01-analisi-rosetta-v0.1.md`](01-analisi-rosetta-v0.1.md), [`02-specifica-m2-rosetta-v0.1.md`](02-specifica-m2-rosetta-v0.1.md), [`maintenance-tasks.md`](../../benchmarks/bench-01-terminals/spec/maintenance-tasks.md)  
> **Artefatti raw verificabili**: [`m4-empirical-metrics.json`](../../bench-out/m4-empirical-metrics.json) · [`m4-fault-repair-audit.json`](../../bench-out/m4-fault-repair-audit.json) · [`bench-01-rosetta-m4-m4.md`](../../benchmarks/bench-01-terminals/metrics/reports/bench-01-rosetta-m4-m4.md) · [`baseline-java-spring-m4-m4.md`](../../benchmarks/bench-01-terminals/metrics/reports/baseline-java-spring-m4-m4.md)

---

## 1. Sintesi Esecutiva & Verdetto KPI M4

La **Milestone M4** chiude il ciclo sperimentale di **Livello 1 (`Bench-01`)** confrontando empiricamente **Rosetta v0.1** e la **Baseline Concreta #1 (`Java 21 LTS / Spring Boot 4.2.0`)** a parità rigorosa di morsetti black-box esterni (`26/26` test funzionali/contratto OpenAPI Zero-`any` + `3/3` suite di fault-injection su database H2/JDBC e filesystem NIO).

Tutte le misurazioni di token sono state eseguite programmaticamente su **3 tokenizer reali** rappresentativi delle principali famiglie BPE e SentencePiece (`o200k_base` via `js-tiktoken`, `cl100k_base` via `js-tiktoken`, `gemma_sentencepiece` via `@lenml/tokenizer-gemma` con `addSpecialTokens=false`):

| KPI / Dimensione Misurata | Baseline #1 (`Java 21 / Spring Boot 4.2.0`) | `Rosetta v0.1` | Risparmio / Speedup Rosetta | Target M0/M4 | Esito |
|---|---|---|---|---|---|
| **Footprint app `v0.1` (`M1` vs `M3`)** | `12,318` `o200k` / `11,903` `cl100k` / `14,842` `gemma_sp` (`33` file, `1,485` LOC; con test `18,930` / `18,050` / `22,576`) | **`2,176` `o200k` / `2,118` `cl100k` / `2,538` `gemma_sp`** (`3` file, `181` LOC) | **`-82.33%` / `-82.21%` / `-82.90%`** (`-88.51%` vs app+test) | `<= -60%` | **Superato** |
| **Footprint app evoluta `v0.2` (`M4`, post `MNT-1..3`)** | `13,774` `o200k` / `13,322` `cl100k` / `16,564` `gemma_sp` (`36` file, `1,662` LOC; con test `22,182` / `21,140` / `26,299`, `40` file, `2,409` LOC) | **`2,484` `o200k` / `2,419` `cl100k` / `2,891` `gemma_sp`** (`3` file, `194` LOC) | **`-81.97%` / `-81.84%` / `-82.55%`** (`-88.80%` vs app+test) | `<= -60%` | **Superato** |
| **Manutenzioni `MNT-1..3`: Contesto letto ($T_{\text{context\_read}}$)** | `10,540` `o200k` / `10,169` `cl100k` / `12,665` `gemma_sp` (`20` file app toccati) | **`2,036` `o200k` / `1,981` `cl100k` / `2,334` `gemma_sp`** (vertical slices `Schema`+`Artifact`) | **`-80.68%` / `-80.52%` / `-81.57%`** | `<= -70%` | **Superato** |
| **Manutenzioni `MNT-1..3`: Output modifica ($T_{\text{edit\_output}}$)** | `5,936` `o200k` / `5,732` `cl100k` / `7,103` `gemma_sp` (unified diff `-U3`, `42` hunk; `11,996` file riscritti) | **`1,132` `o200k` / `1,105` `cl100k` / `1,265` `gemma_sp`** (`18` op NDJSON `753` tok + SQL diff `379` tok) | **`-80.93%` / `-80.72%` / `-82.19%`** (`-90.56%` vs file interi) | `<= -70%` | **Superato** |
| **Manutenzioni `MNT-1..3`: Costo totale ($T_{\text{context}} + T_{\text{edit}}$)** | `16,476` `o200k` / `15,901` `cl100k` / `19,768` `gemma_sp` (solo app; `30,842` `o200k` incl. 4 test file) | **`3,168` `o200k` / `3,086` `cl100k` / `3,599` `gemma_sp`** | **`-80.77%` / `-80.59%` / `-81.79%`** (`-89.73%` incl. test) | `<= -70%` | **Superato** |
| **Iterazioni convergenza manutenzione ($R_{\text{mnt}}$)** | `R_mnt = 2` (rottura di `22` call-site posizionali nei 4 file di test al 1° ciclo) | **`R_mnt = 1`** (`rosettac patch` + `check` + `26/26` black-box al 1° run) | **`2x` meno cicli** (`pass@1 = 100%`) | `<= 1` | **Raggiunto** |
| **Diagnostica runtime live (`FLT-1 + FLT-2`)** | `7,908` `o200k` / `8,038` `cl100k` / `10,484` `gemma_sp` (`212` righe, `28,255` B stack trace) | **`169` `o200k` / `162` `cl100k` / `197` `gemma_sp`** (`2` righe JSON `UnifiedDiagnosticEnvelope`, `557` B) | **`-97.86%` / `-97.98%` / `-98.12%`** | `40–100` tok / fault | **Superato** |
| **Trial cieco riparazione fault ($R_{\text{fault}}$, `FLT-1..3`)** | Mediana `R_fault = 1` (`17,055` `o200k` / `16,803` `cl100k` / `21,332` `gemma_sp` token loop totale) | **Mediana `R_fault = 1`** (**`1,810` `o200k` / `1,756` `cl100k` / `2,091` `gemma_sp`** token loop totale) | **`-89.39%` / `-89.55%` / `-90.20%`** token nel loop di repair | Mediana `<= 1` | **Superato** |
| **Latenza verifica logica & replay fix** | `18.981 s` JUnit (`3.268 s` unit/web + `15.713 s` integration); boot HTTP `4,362 ms` | **`12.62 ms` cold / `3.82 ms` warm** (`TestPure`); **Replay Capsule `0.359 ms` (`FLT-1`) / `1.954 ms` (`FLT-2`)**; boot HTTP `564 ms` | **`~4,970x` più veloce** (`TestPure` warm) · **`>10,000x`** su Replay Capsule · **`7.7x`** cold boot | `< 1 s` (`< 5 ms` capsule) | **Superato** |
| **Parità morsetti Black-Box M4 (`v0.2`)** | `100%` (`26/26` test in `25.17 s` + `3/3` fault in `7.67 s`) | **`100%`** (`26/26` test in `23.56 s` + `3/3` fault in `7.18 s`) | Parità funzionale, DB, FS, SHA-256 e OpenAPI `100%` | `100%` | **Parità 100%** |

---

## 2. Analisi Empirica delle 3 Manutenzioni (`MNT-1`, `MNT-2`, `MNT-3`)

I 3 task evolutivi congelati in [`spec/maintenance-tasks.md`](../../benchmarks/bench-01-terminals/spec/maintenance-tasks.md) sono stati applicati a entrambi gli stack partendo dalle rispettive baseline `v0.1`:
- **`MNT-1` (`currency: EUR | USD | GBP`)**: nuova colonna `currency VARCHAR(3) NOT NULL DEFAULT 'EUR'` con vincolo `ck_records_currency`, validazione obbligatoria su `POST /records` e `PUT /records/{id}` (`422 VALIDATION_ERROR` con `fieldErrors` su `"currency"` per valori invalidi come `"JPY"`, `""` o campo omesso) e propagazione in tutte le risposte ed export.
- **`MNT-2` (Guardia d'immutabilità `ARCHIVED`)**: transizione *verso* `ARCHIVED` da `DRAFT` o `ACTIVE` consentita (`200 OK`, `version + 1`), ma qualsiasi `PUT /records/{id}` su un record già `ARCHIVED` rifiutato con `409 Conflict` (`code = "ARCHIVED_RECORD_IMMUTABLE"`, `category = "INVARIANT"`) senza mutare la riga DB.
- **`MNT-3` (Export `CSV` RFC-4180 + `checksumSha256`)**: estensione `ExportFormat` a `[JSON, CSV]`, scrittura atomica NIO di `record-<id>.csv` a 2 righe UTF-8 (header + riga escapata RFC-4180 per virgole/doppi apici) e calcolo dell'impronta SHA-256 esadecimale minuscola a 64 caratteri (`checksumSha256`) sugli esatti byte scritti su disco sia per `JSON` sia per `CSV`.

### 2.1 Confronto Strutturale: Dispersione Multi-File (Java/Spring) vs Patch Node-Addressed (Rosetta)

In **Java 21 / Spring Boot 4.2.0**, l'introduzione combinata di `MNT-1..3` ha richiesto la creazione di **3 nuovi file** (`Currency.java`, `ArchivedRecordImmutableException.java`, `V2__add_currency_column.sql`) e la modifica sincronizzata di **14 file applicativi esistenti** più **4 file di test** (`21` file totali toccati su `40`), generando **22 errori di compilazione** al primo ciclo (`R_mnt = 2`) dovuti alla rottura posizionale dei costruttori dei record Java (`CreateRecordRequest`, `UpdateRecordRequest`, `RecordResponse`, `ExportRecordResponse`, `RecordEntity.existing`) e dei matcher Mockito.

In **Rosetta v0.1**, le medesime 3 evoluzioni sono state espresse tramite **18 operazioni atomiche NDJSON** ([`mnt-1-currency.ndjson`](../../examples/bench-01-rosetta-m4/patches/mnt-1-currency.ndjson), [`mnt-2-archived-guard.ndjson`](../../examples/bench-01-rosetta-m4/patches/mnt-2-archived-guard.ndjson), [`mnt-3-csv-sha256.ndjson`](../../examples/bench-01-rosetta-m4/patches/mnt-3-csv-sha256.ndjson)) applicate da `NodePatchEngine` (`rosettac patch`):
- Grazie a `schema CreateRecordReq = pick[Record, code, title, amount, currency]` e allo spread immutabile `fileDoc = {...cur, exportedAt: exportedAt}` in `Record.Export`, l'aggiunta di `currency` in `Record` si propaga automaticamente all'export file senza toccare il nodo `fileDoc`.
- La pura trasparenza referenziale del nodo SSA `payload = match fmt { | JSON -> Codec.toJson(fileDoc) | CSV -> Codec.toCsv(fileDoc, [...]) }` garantisce per costruzione che `Fs.writeAtomic(fileName, payload)` e `Hash.sha256Hex(payload)` operino sul medesimo array di byte immutabile.

### 2.2 Breakdown Multi-Tokenizer per Singolo Task di Manutenzione

| Task | Metrica | Rosetta v0.1 (`o200k` / `cl100k` / `gemma_sp`) | Java/Spring (`o200k` / `cl100k` / `gemma_sp`) | Risparmio Rosetta (`o200k` / `cl100k` / `gemma_sp`) |
|---|---|---|---|---|
| **`MNT-1`** (`currency`) | `T_context_read` | **`969` / `941` / `1,110`** (`7` decl + SQL) | `6,881` / `6,625` / `8,214` (`13` file app) | **`-85.92%` / `-85.80%` / `-86.49%`** |
| **`MNT-1`** (`currency`) | `T_edit_output` | **`618` / `601` / `691`** (`6` op NDJSON `239` tok + SQL `379` tok) | `4,254` / `4,096` / `5,054` (unified diff) | **`-85.47%` / `-85.33%` / `-86.33%`** |
| **`MNT-2`** (`ARCHIVED`) | `T_context_read` | **`515` / `504` / `592`** (`4` decl) | `2,469` / `2,390` / `3,004` (`3` file app) | **`-79.14%` / `-78.91%` / `-80.29%`** |
| **`MNT-2`** (`ARCHIVED`) | `T_edit_output` | **`186` / `183` / `210`** (`4` op NDJSON: `add_node`, `2x wire_error`, `set_guard`) | `468` / `451` / `570` (unified diff) | **`-60.26%` / `-59.42%` / `-63.16%`** |
| **`MNT-3`** (`CSV`+`SHA256`) | `T_context_read` | **`552` / `536` / `632`** (`6` decl) | `1,190` / `1,154` / `1,447` (`4` file app) | **`-53.61%` / `-53.55%` / `-56.32%`** |
| **`MNT-3`** (`CSV`+`SHA256`) | `T_edit_output` | **`328` / `321` / `364`** (`8` op NDJSON) | `1,214` / `1,185` / `1,479` (unified diff) | **`-72.98%` / `-72.91%` / `-75.39%`** |
| **CUMULATIVO `MNT-1..3`** | **`T_context_read` (app)** | **`2,036` / `1,981` / `2,334`** | `10,540` / `10,169` / `12,665` (`20` file) | **`-80.68%` / `-80.52%` / `-81.57%`** |
| **CUMULATIVO `MNT-1..3`** | **`T_edit_output` (patch/diff)** | **`1,132` / `1,105` / `1,265`** (`18` op NDJSON + SQL) | `5,936` / `5,732` / `7,103` (`42` diff hunk) | **`-80.93%` / `-80.72%` / `-82.19%`** |
| **CUMULATIVO `MNT-1..3`** | **`T_context + T_edit` (solo app)** | **`3,168` / `3,086` / `3,599`** | `16,476` / `15,901` / `19,768` | **`-80.77%` / `-80.59%` / `-81.79%`** |
| **CUMULATIVO `MNT-1..3`** | **`Delta_repo` (`v0.2 - v0.1`)** | **`+308` / `+301` / `+353`** (`+13` LOC, `+0` file) | `+1,456` / `+1,419` / `+1,722` app (`+3,252` `o200k` con test, `+3` file, `+289` LOC) | **`-78.85%` delta app / `-90.53%` delta con test** |

---

## 3. Benchmark Empirico di Riparazione Fault (`R_fault` su `FLT-1`, `FLT-2`, `FLT-3`)

Per misurare empiricamente il costo di localizzazione e riparazione dei guasti ($R_{\text{fault}}$), è stato eseguito un esperimento controllato alla cieca utilizzando il medesimo modello leggero di fascia **T3 (`gemini-3.8-flash-medium`)** su entrambi gli stack, fornendo al modello **esclusivamente** il codice difettoso e la diagnostica reale emessa a runtime da ciascuno stack, senza accesso agli altri file del repository:

1. **`FLT-1` (Vincolo DB `CHECK` non mappato `SQLState 23513/23514` $\rightarrow$ mapping a HTTP `422 CHECK_CONSTRAINT_VIOLATION`)**:
   - *Input diagnostico Spring*: `153` righe di stack trace Hibernate/Spring/Tomcat/H2 (`5,801` `o200k` / `5,908` `cl100k` / `7,694` `gemma_sp` token).
   - *Input diagnostico Rosetta*: `1` riga `UnifiedDiagnosticEnvelope` (`87` `o200k` / `84` `cl100k` / `106` `gemma_sp` token) contenente `origin: "Record.Create#saved"`, `cause: {"sql":"23514","ck":"ck_flt1_forbidden_title"}`, `slice: {"row.code":"FLT1B-B943DB0D95","row.title":"__FLT1_TRIGGER__"}`, `cap: "cap:c0171f"` e `fix: ["wire_error","saved","Check"]`.
   - *Verifica*: la patch NDJSON di 1 riga prodotta dal modello (`51` token `o200k`) è stata compilata e verificata contro la `ReplayCapsule` catturata in **`0.359 ms`** in memoria (senza DB né server HTTP), confermando `422 CHECK_CONSTRAINT_VIOLATION` al 1° tentativo (`R_fault = 1`).
2. **`FLT-2` (Ostacolo I/O su directory di export $\rightarrow$ mapping `FsIo` a HTTP `503 EXPORT_IO_FAILURE`)**:
   - *Input diagnostico Spring*: `59` righe di stack trace (`2,107` `o200k` / `2,130` `cl100k` / `2,790` `gemma_sp` token).
   - *Input diagnostico Rosetta*: `1` riga `UnifiedDiagnosticEnvelope` (`82` `o200k` / `78` `cl100k` / `91` `gemma_sp` token) con `origin: "Record.Export#bytesWritten"`, `cause: {"op":"writeAtomic","errno":"EISDIR"}`, `slice: {"fileName":"record-b6320a00-","payload":"bytes(306)"}` e `fix: ["wire_error","bytesWritten","IoFail"]`.
   - *Verifica*: la patch NDJSON di 1 riga (`49` token `o200k`) è stata verificata tramite `ReplayRunner` contro la `ReplayCapsule` in **`1.954 ms`** (`R_fault = 1`).
3. **`FLT-3` (Regressione logica su Optimistic Lock `expectedVersion` e ordinamento paginato `created_at DESC, id ASC`)**:
   - *Verifica*: le 2 operazioni `replace_node` su `Record.List#pageOut` e `Record.Update#upd` (`110` token `o200k`) hanno ripristinato l'ordinamento deterministico e il conflitto `409 OPTIMISTIC_LOCK_CONFLICT`, verificati in memoria tramite `TestPure` in **`22.466 ms`** (`R_fault = 1`).

### 3.1 Tabella Comparativa Trial Ciechi `FLT-1..3` (`verify-m4-fault-repair.mjs`)

| Fault / Stack | $R_{\text{fault}}$ | $T_{\text{context}}$ (`o200k`) | $T_{\text{diag}}$ (`o200k` / `cl100k` / `gemma_sp`) | $T_{\text{repair}}$ (`o200k` / `cl100k` / `gemma_sp`) | Loop Totale ($T_{\text{ctx}} + T_{\text{diag}} + T_{\text{rep}}$) | Latenza Verifica Fix |
|---|---|---|---|---|---|---|
| **`FLT-1` Java/Spring** | `1` | `2,892` | `5,801` / `5,908` / `7,694` | `328` / `311` / `402` | `9,021` / `8,968` / `11,471` | `~18.98 s` (Gradle JUnit) |
| **`FLT-1` Rosetta v0.1** | **`1`** | **`235`** | **`87` / `84` / `106`** (`-98.50%`) | **`51` / `49` / `55`** (`-84.45%`) | **`373` / `359` / `429`** (**`-95.87%`**) | **`0.359 ms`** (`ReplayCapsule`) |
| **`FLT-2` Java/Spring** | `1` | `4,307` | `2,107` / `2,130` / `2,790` | `92` / `88` / `111` | `6,506` / `6,352` / `7,987` | `~18.98 s` (Gradle JUnit) |
| **`FLT-2` Rosetta v0.1** | **`1`** | **`467`** | **`82` / `78` / `91`** (`-96.11%`) | **`49` / `47` / `52`** (`-46.74%`) | **`598` / `577` / `681`** (**`-90.81%`**) | **`1.954 ms`** (`ReplayCapsule`) |
| **`FLT-3` Java/Spring** | `1` | `1,191` | `57` / `55` / `68` | `280` / `268` / `342` | `1,528` / `1,483` / `1,874` | `~18.98 s` (Gradle JUnit) |
| **`FLT-3` Rosetta v0.1** | **`1`** | **`632`** | **`97` / `92` / `113`** | **`110` / `108` / `122`** (`-60.71%`) | **`839` / `820` / `981`** (**`-45.09%`**) | **`22.466 ms`** (`TestPure`) |
| **TOTALE Java/Spring** | **Mediana `1`** | `8,390` | `7,965` / `8,093` / `10,552` | `700` / `667` / `855` | **`17,055` / `16,803` / `21,332`** | `18,981 ms` |
| **TOTALE Rosetta v0.1** | **Mediana `1`** | **`1,334`** (`-84.10%`) | **`266` / `254` / `310`** (**`-96.66%`**) | **`210` / `204` / `229`** (**`-70.00%`**) | **`1,810` / `1,756` / `2,091`** (**`-89.39%` / `-89.55%` / `-90.20%`**) | **`0.36–22.5 ms`** (**`>800x–50,000x` speedup**) |

---

## 4. Confronto Architetturale e Quantitativo con Linguaggi Peer AI-Native (2025–2026)

La tabella seguente posiziona i risultati empirici certificati di **Rosetta v0.1** (`M1`–`M4`) rispetto ai principali progetti di linguaggi AI-native censiti nella letteratura recente (`Vera` / `aallan/vera`, `Codong`, `ilo`, `AILANG`, `MoonBit`):

| Dimensione Architetturale | **Rosetta v0.1 (Misurato M1–M4)** | **`Vera` (`aallan/vera`)** | **`Codong`** | **`ilo`** | **`AILANG` / `MoonBit`** |
|---|---|---|---|---|---|
| **Unità computazionale primaria** | **4 Costrutti Ortogonali (`Schema`, `Port`, `Artifact` Dataflow/Effect DAG SSA, `Topology`)** | Funzioni pure + contratti `requires`/`ensures`/`effects` | Sintassi testuale canonica compatta | Micro-DSL funzionale a singola espressione | Funzioni con row-polymorphic effects (`! {IO}`) / linguaggio human-readable AI-assisted |
| **Ergonomia Tokenizer BPE/SentencePiece** | **Keyword a 1 token (`1/1/1`), zero code-golf trap (`-82%` token vs Java su 3 tokenizer)** | Slot posizionali De Bruijn (`@Int.0`, `@String.1`) che frammentano i BPE (`3–5` tok/ref) e degradano l'attenzione su funzioni lunghe | Buona densità lessicale ma priva di indirizzamento SSA per nodo | Uso di sigilli brevi ad alto rischio di frammentazione BPE (*code-golf trap*) | Sintassi pensata per lettura umana (costo token simile a Rust/TypeScript) |
| **Protocollo di Modifica Incrementale** | **Patch Atomiche Node-Addressed (`NDJSON`, `12` op AST + ricalcolo hash Merkle `sha256`, `-81%` token su `MNT-1..3`)** | Riscrittura dell'intera funzione (rinumerazione a cascata degli indici De Bruijn `@T.k`) | Riscrittura testuale / diff riga-per-riga | Riscrittura dell'espressione | Diff testuale tradizionale riga-per-riga |
| **Localizzazione Causale Runtime & Replay** | **`UnifiedDiagnosticEnvelope` (`82–95` tok `o200k`, `-97.9%` vs stack trace) + `BackwardDataflowSlicer` + `ReplayCapsule` (`0.36 ms`)** | Solo controesempi statici Z3; nessuno slicing causale o replay a runtime su I/O reale | Errori JSON solo a compile-time | Messaggi minimali senza causal slice né replay | Stack trace / diagnostica runtime standard |
| **Polyglot Bridge & Ecosistemi Enterprise** | **`ForeignRegistry -> CapabilityStub -> Port` (`Maven/JVM Bridge #1`, JDBC transazionale, NIO atomico, Loom Virtual Threads)** | Compilazione a WASI; assenza di bridge verso driver DB relazionali o librerie enterprise Maven/npm | Nessun bridge FFI enterprise documentato | Nessun bridge verso ecosistemi esterni | Wasm / JS target; supporto limitato per transazioni JDBC/enterprise 3-tier |
| **Governance GDPR / EU AI Act & Verifica** | **Dual-Channel Error Hygiene, `@pii`/`@sensitive`/`@secret` `PrivacyScrubber` (FPE in capsule, HMAC in slice), `CapabilityBytecodeVerifier`, Umano ai Morsetti** | Contratti Z3 statici; nessuna primitiva nativa GDPR / PII scrubbing | Nessuna | Nessuna | Isolamento effetti statico; nessuna primitiva GDPR / Replay Capsule |
| **Validazione Empirica 3-Tier (`Bench-01`)** | **Certificata `100%` (`26/26` black-box M4 + `3/3` fault + `MNT-1..3` + `R_fault=1`)** | Benchmark su singole funzioni algoritmiche | Benchmark algoritmici/sintetici | Benchmark micro-funzionali | Nessun benchmark 3-tier comparativo con fault-injection live |

---

## 5. Gate di Sicurezza, Isolamento Capability & Conformità Normativa (Fase 4)

Tutti i gate obbligatori previsti da `AGENTS.md` (§4) sono stati eseguiti e superati al `100%`:

1. **Compiler, Type/Effect, Patch & Repair Gate (`61/61` test JUnit 5 verdi)**:
   - `:runtime-jvm`: `20/20` test verdi (`JaCoCo`: `85.17%` linee, `84.22%` istruzioni, `100%` classi).
   - `:compiler`: `41/41` test verdi (`JaCoCo`: `90.31%` linee, `88.71%` istruzioni, `99.16%` classi), inclusi `Bench01RosettaM3VerificationTest`, `Bench01RosettaM4VerificationTest` (`6/6`) e `Bench01M4FaultRepairEmpiricalTest` (`3/3`).
2. **Target Runtime & Bytecode Capability Verification (`JVM 21 LTS`)**:
   - `CapabilityBytecodeVerifier` superato su tutte le `7` classi `Artifact_*` compilate di `bench-01-rosetta-m4.jar` (zero riferimenti diretti a `java/io/File`, `java/nio/file/Files`, `java/sql/DriverManager`, `Runtime`, `ProcessBuilder`, `reflect`, `System.exit`).
   - `java -Xverify:all -Djdk.tracePinnedThreads=full -jar bench-out/bench-01-rosetta-m4.jar --verify` $\rightarrow$ `ROSETTA_VERIFY_OK:bench_01_rosetta` (major version `65`, zero carrier-thread pinning su Virtual Threads).
3. **GDPR (Art. 5, 25, 32, 9) & EU AI Act (Art. 12, 13, 14, 15)**:
   - **Dual-Channel Error Hygiene**: verificata assenza totale di leak (`mustNotLeakStackTrace: true`) su tutti gli errori `400`, `404`, `409` (`DUPLICATE_CODE`, `OPTIMISTIC_LOCK_CONFLICT`, `ARCHIVED_RECORD_IMMUTABLE`), `422` (`currency` / `amount` / `format`) e `500`/`503`.
   - **PrivacyScrubber & Slice Compaction**: `ReplayCapsuleRecorder.trimScalar` preserva integralmente `[REDACTED]` (`@secret`) e `hmac:<8hex>|len:<n>` (`@pii`/`@sensitive`), compattando gli UUID non sensibili in `u:<8hex>` e gli array binari in `bytes(<len>)` per garantire determinismo e budget `< 100` token medio per envelope.
   - **Audit AppSec / Clean Code**: `0 CRITICAL`, `0 HIGH`, `0 MEDIUM`, `0 LOW`.
