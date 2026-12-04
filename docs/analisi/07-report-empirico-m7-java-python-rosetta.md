# Report Empirico Milestone M7 — `Bench-02: ExpenseFlow` (Out-of-Sample Polyglot: Java 21/Spring Boot 4.2 vs Python 3.14/FastAPI vs Rosetta v0.2 JVM + WASM)

> **Data**: 2026-12-03  
> **Milestone**: `M7` (`Bench-02: ExpenseFlow`) — Prima validazione **out-of-sample** a **Zero-Touch Compiler Freeze**  
> **Dataset JSON sorgente**: [`bench-out/m7-empirical-metrics.json`](../../bench-out/m7-empirical-metrics.json)  
> **Specifica congelata**: [`docs/analisi/06-piano-bench02-expenseflow-polyglot-m7.md`](06-piano-bench02-expenseflow-polyglot-m7.md)

---

## 1. Executive Summary & Verdetto Out-of-Sample

La Milestone **M7** ha sottoposto **Rosetta v0.2** al primo test **out-of-sample** su un dominio enterprise completamente nuovo (**`ExpenseFlow`**: rimborsi spese aziendali con `Operator`, `CostCenter`, `ExpenseClaim`, approvazione a 4 occhi, optimistic locking, emissione voucher atomica JSON/CSV con SHA-256 e vincoli GDPR su IBAN/email/password), confrontandolo contro **due baseline idiomatiche e snelle**:

1. **Java 21 LTS / Spring Boot 4.2.0** (`benchmarks/baseline-java-spring-expenseflow/`): records DTO raggruppati, `DomainException` centralizzato, JPA + Flyway + H2 PostgreSQL mode, Virtual Threads, JaCoCo `84.40%` linee.
2. **Python 3.14.3 / FastAPI 0.165 + Pydantic v2 + SQLite** (`benchmarks/baseline-python-fastapi-expenseflow/`): architettura snella a 6 file applicativi, validazione strict `extra="forbid"`, `pytest` `6/6` verde.
3. **Rosetta v0.2** (`examples/expenseflow-rosetta/` e `examples/expenseflow-rosetta-v2/`): **stesso sorgente `.ros`** compilato in parallelo verso **Target #1 JVM 21** e **Target #2 WASM/WIT** con **Zero-Touch Compiler Freeze** (`0` file modificati in `compiler/`, `runtime-jvm/` e `benchmarks/bench-01-terminals/suite-m5/wasm-host-runner.mjs`).

### Risultati Chiave (`o200k_base`, `v2` certificata `100%` su tutti e 4 i runtime)

| KPI | Java 21 / Spring Boot 4.2 | Python 3.14 / FastAPI | **Rosetta v0.2 (JVM + WASM)** | Delta Rosetta vs Java | Delta Rosetta vs Python |
|---|---:|---:|---:|---:|---:|
| **Token Codice Applicativo (`v2`)** | `19,895` (`23` file) | `10,230` (`6` file) | **`4,607`** (`2` file) | **`-76.84%`** | **`-54.97%`** |
| **Token Repository Completo (`v2`)** | `28,331` (`26` file) | `17,302` (`8` file) | **`4,663`** (`3` file) | **`-83.54%`** | **`-73.05%`** |
| **Manutenzione `CR-1 + CR-2` (`T_ctx + T_edit`)** | `23,199` (`R = 1, 2`) | `19,586` (`R = 1, 2`) | **`3,806`** (**`R = 1, 1`**, `pass@1`) | **`-83.59%`** | **`-80.57%`** |
| **Fault Repair `FLT-1` (`T_diag + T_ctx + T_fix`)** | `6,423` | `9,497` | **`1,299`** (`Replay: 0.369 ms`) | **`-79.78%`** | **`-86.32%`** |
| **Test In-Memory / Unit (`v2`)** | `19,723 ms` (JUnit 5) | `1,385 ms` (`pytest`) | **`2.046 ms`** (`TestPure` 12 ep) | **`9,640x` più veloce** | **`677x` più veloce** |
| **Boot Time Server (`v2`)** | `5,220 ms` | `541 ms` | **`685 ms` (JVM) / `110 ms` (WASM)** | **`-86.9%` / `-97.9%`** | `+26.6%` / **`-79.7%`** |
| **Dimensione Artefatto Eseguibile (`v2`)** | `60.56 MB` (fat JAR) | Runtime + `.venv` | **`6.95 MB` (JAR) / `11.47 KB` (`.wasm`)** | **`-88.5%` / `-99.98%`** | — |
| **Verifica Formale Compile-Time (SMT)** | Nessuna | Nessuna | **`80` obblighi `UNSAT`** | Unico | Unico |
| **Parità Black-Box (`11/11` casi, `12/12` ep)** | **PASS (`100%`)** | **PASS (`100%`)** | **PASS (`100%` JVM + `100%` WASM)** | Parità esatta | Parità esatta |

**Verdetto**: Anche su un dominio completamente nuovo e contro una baseline Python/FastAPI molto compatta (`-48.58%` token rispetto a Java), **Rosetta v0.2 abbatte i token applicativi del `-54.97%` rispetto a Python e del `-76.84%` rispetto a Java**, e — risultato ancora più marcato — **abbatte i costi operativi di manutenzione (`-80.57%` vs Python, `-83.59%` vs Java) e di diagnosi/riparazione guasti (`-86.32%` vs Python, `-79.78%` vs Java)** grazie a `rosettac slice`, patching atomico NDJSON e diagnostica causale con `ReplayCapsule` sub-millisecondo.

---

## 2. Gate Preventivo GDPR & EU AI Act

Prima dell'implementazione è stato eseguito il gate di conformità (`privacy-ai-compliance-agent`) sul dominio `ExpenseFlow`:

- **Classificazione dati**: `email`, `fullName` (`@pii`); `iban` (`@sensitive`); `password`, `passwordHash`, `token` (`@secret`).
- **Contract Zero-Leak**: nessuna risposta d'errore (`400`/`401`/`403`/`404`/`409`/`422`/`500`/`503`) espone `input`/`rejectedValue`, IBAN, email o password; path malformati con IBAN vengono redatti a `[REDACTED]`.
- **Voucher Pseudonimizzati**: i voucher JSON/CSV espongono solo `claimantId` e `approverId` (UUID), mai `iban`, `email` o `fullName`.
- **Evidenza Empirica Zero-Leak**: verificata automaticamente su tutti e 4 i runtime nella suite black-box (`v1` e `v2`), nei log server e nelle risposte `FLT-1`/`FLT-2`, nelle `ReplayCapsule` (`2,152 B` / `2,128 B` con `hmac:<hash>|len:<n>`) e nei controesempi SMT (`<REDACTED:SENSITIVE>`, `<REDACTED:PII>`, `<REDACTED:SECRET>`).

---

## 3. Fase A (`v1` & `v2`): Audit Multi-Tokenizer del Codice Sorgente

Tutti i conteggi sono stati calcolati offline su **3 tokenizer reali** appartenenti a **2 famiglie distinte** (`js-tiktoken` BPE `o200k_base` / `cl100k_base` e `@lenml/tokenizer-gemma` SentencePiece) tramite [`benchmarks/bench-02-expenseflow/measure-m7-benchmark.mjs`](../../benchmarks/bench-02-expenseflow/measure-m7-benchmark.mjs).

### 3.1 Codice Applicativo (`appSrc`) & Repository Completo (`repoTotal`) — `v1` e `v2`

| Versione & Stack | File (`app` / `repo`) | LOC (`app` / `repo`) | `o200k_base` (`app` / `repo`) | `cl100k_base` (`app` / `repo`) | `gemma_sp` (`app` / `repo`) |
|---|---:|---:|---:|---:|---:|
| **`v1` — Java 21 / Spring Boot 4.2** | `21` / `24` | `2,144` / `2,744` | `18,431` / `25,361` | `17,879` / `24,550` | `21,793` / `29,828` |
| **`v1` — Python 3.14 / FastAPI** | `6` / `8` | `1,017` / `1,717` | `9,308` / `15,896` | `9,241` / `15,812` | `11,156` / `19,176` |
| **`v1` — Rosetta v0.2** | **`2` / `3`** | **`357` / `363`** | **`4,093` / `4,147`** | **`3,991` / `4,045`** | **`4,677` / `4,739`** |
| **`v2` — Java 21 / Spring Boot 4.2** | `23` / `26` | `2,304` / `3,003` | `19,895` / `28,331` | `19,350` / `27,472` | `23,466` / `33,187` |
| **`v2` — Python 3.14 / FastAPI** | `6` / `8` | `1,119` / `1,857` | `10,230` / `17,302` | `10,163` / `17,212` | `12,250` / `20,855` |
| **`v2` — Rosetta v0.2** | **`2` / `3`** | **`380` / `386`** | **`4,607` / `4,663`** | **`4,513` / `4,569`** | **`5,254` / `5,319`** |

**Osservazione cross-tokenizer**: il risparmio di Rosetta è coerente su tutte e tre le codifiche (`v2` `appSrc` vs Java: `-76.84%` `o200k`, `-76.68%` `cl100k`, `-77.61%` `gemma_sp`; vs Python: `-54.97%` `o200k`, `-55.59%` `cl100k`, `-57.11%` `gemma_sp`), confermando l'assenza di *code-golf trap* o bias di tokenizer.

---

## 4. Fase B (`CR-1` & `CR-2`): Costo Reale di Manutenzione (`T_ctx`, `T_edit`, `R_mnt`)

Due Change Request realistiche applicate in sequenza (`v1 -> CR-1 -> CR-2 = v2`):

- **`CR-1` (Franchigia `MEALS`)**: aggiunta di `reimbursableCents` (`max(0, amountCents - 500)` per `MEALS`, altrimenti `amountCents`) su DB, schema/DTO, `POST /api/claims` e `PUT /api/claims/{id}` + invariante SMT `0 <= reimbursableCents <= amountCents`.
- **`CR-2` (Voucher Multi-Formato `JSON | CSV` + Idempotenza + SHA-256)**: supporto `{"format":"JSON"|"CSV"}` su `POST /api/claims/{id}/voucher` (CSV RFC-4180 a 13 colonne identico byte-per-byte su tutti e 4 i runtime), `checksumSha256` e guardia `voucherIssued -> 409 VOUCHER_ALREADY_ISSUED`.

| Change Request & Stack | Iterazioni `R_mnt` | Contesto Letto | `T_ctx` (`o200k`) | `T_edit` (`o200k`) | **`T_total` (`o200k`)** | `T_total` (`cl100k` / `gemma`) |
|---|---:|---|---:|---:|---:|---:|
| **`CR-1` — Java / Spring Boot** | `1` | `5` file | `7,131` | `2,153` | `9,284` | `9,148` / `10,772` |
| **`CR-1` — Python / FastAPI** | `1` | `3` file | `7,772` | `1,443` | `9,215` | `9,169` / `10,966` |
| **`CR-1` — Rosetta v0.2** | **`1` (`pass@1`)** | `index` + `slice` (`4` art.) | **`1,657`** | **`427`** (`7` op NDJSON) | **`2,084`** | **`2,051` / `2,298`** |
| **`CR-2` — Java / Spring Boot** | `2` | `6` file | `9,673` | `4,242` | `13,915` | `13,706` / `16,134` |
| **`CR-2` — Python / FastAPI** | `2` | `3` file | `7,962` | `2,409` | `10,371` | `10,317` / `12,368` |
| **`CR-2` — Rosetta v0.2** | **`1` (`pass@1`)** | `index` + `slice` (`2` art.) | **`1,110`** | **`612`** (`14` op NDJSON) | **`1,722`** | **`1,706` / `1,870`** |
| **Totale `CR-1 + CR-2` — Java** | `3` | `11` letture file | `16,804` | `6,395` | `23,199` | `22,854` / `26,906` |
| **Totale `CR-1 + CR-2` — Python** | `3` | `6` letture file | `15,734` | `3,852` | `19,586` | `19,486` / `23,334` |
| **Totale `CR-1 + CR-2` — Rosetta** | **`2` (`100% pass@1`)** | `index` + `2` slice | **`2,767`** | **`1,039`** (`21` op) | **`3,806`** | **`3,757` / `4,168`** |

**Insight chiave (perché Python costa `5.1x` più di Rosetta in manutenzione)**: sebbene Python/FastAPI sia quasi la metà di Java in scrittura iniziale (`-48.6%`), l'assenza di *vertical slicing* strutturale costringe l'agente IA a caricare l'intero `app/main.py` (`~7k` token) ad ogni CR, rendendo `CR-1` in Python (`9,215` token) quasi identica a Java (`9,284` token). Rosetta estrae con `rosettac slice` solo gli artifact impattati (`1,110–1,657` token) e applica patch NDJSON indirizzate per `node_id` con **`R_mnt = 1`** (`-80.57%` vs Python, `-83.59%` vs Java). Inoltre, su `CR-2` Python ha subito un bug platform-specific su Windows (`os.open` senza `os.O_BINARY` che convertiva `\n` in `\r\n`, rompendo `checksumSha256`), mentre su Rosetta `Codec.toCsv` + `Fs.writeAtomic` è deterministico per costruzione (`R_mnt = 1`).

---

## 5. Fase C (`FLT-1` & `FLT-2`): Fault Injection, Localizzazione Causale & ReplayCapsule

### 5.1 `FLT-1`: Vincolo SQL `CHECK` iniettato a caldo (`ck_training_cap`: `category <> 'TRAINING' OR amount_cents <= 200000`) + Sonda Zero-Leak PII/IBAN

| Stack | Esito pre-fix -> post-fix | Zero-Leak PII/IBAN | `T_diag` (`o200k`) | `T_ctx` (`o200k`) | `T_fix` (`o200k`) | **`T_total` (`o200k`)** | Verifica Repair |
|---|---|---|---:|---:|---:|---:|---|
| **Java / Spring Boot** | `500` -> **`422 POLICY_CHECK_VIOLATION`** | **PASS** | `305` | `5,625` | `493` | `6,423` | Rebuild `bootJar` + `test` (`49 s`) |
| **Python / FastAPI** | `500` -> **`422 POLICY_CHECK_VIOLATION`** | **PASS** | `1,866` (traceback `6.4 KB`) | `6,987` | `644` | `9,497` | `pytest` (`0.95 s`) + live re-run |
| **Rosetta v0.2** | `500` -> **`422 POLICY_CHECK_VIOLATION`** | **PASS** (`hmac:` + redazione) | **`79`** (envelope JSON) | **`1,170`** (`slice`) | **`50`** (`1` riga NDJSON) | **`1,299`** | **`ReplayCapsule` `0.369 ms`** (`2,152 B`) |

- Risparmio `FLT-1` di Rosetta: **`-79.78%`** vs Java e **`-86.32%`** vs Python (`T_diag` ridotto di **`23.6x`** rispetto al traceback Uvicorn/Starlette/FastAPI!).

### 5.2 `FLT-2`: Guasto I/O Filesystem su `POST /api/claims/{id}/voucher` (ostacolo directory `voucher-{id}.json/`)

- **Tutti e 3 gli stack** sono stati certificati live con ostacolo filesystem reale: ritorno **`503 VOUCHER_IO_ERROR`**, **`0` file `.tmp` orfani**, `voucher_issued` lasciato `false` sul DB e **ripresa pulita `200 OK`** una volta rimosso l'ostacolo.
- **Rosetta `FLT-2` repair loop** (su handler `FsIo` intenzionalmente misrouted a `500` in `Claim.Voucher#bytes`):
  - `T_diag`: **`81` token** (`origin: "Claim.Voucher#bytes"`, `code: "FS_IO"`, `errno: "EISDIR"`).
  - `T_ctx`: **`1,123` token** (`vertical slice` di `Claim.Voucher`).
  - `T_fix`: **`51` token** (`1` riga NDJSON `wire_error`).
  - `T_total`: **`1,255` token**, verificato in memoria via **`ReplayCapsule` in `0.224 ms`** (`2,128 B`, `R_fault = 1`).

---

## 6. Verifica Formale SMT & Parità Cross-Target (`JVM == WASM`)

- **Obblighi SMT dimostrati `UNSAT` a compile-time**: **`68`** su `v1` -> **`80`** su `v2` (`bench-out/expenseflow-rosetta-v2.smt2`).
- **4 Controesempi SMT Live catturati a compile-time** (`bench-out/m7-smt-envelopes.jsonl`):
  1. `missingSelfApprovalGuard` (rimozione guardia `noSelf` in `Claim.Decide`): **`89` token** (`o200k`), blocca `uid == cur.claimantId` prima di generare bytecode/WASM.
  2. `missingCostCenterCapGuard` (off-by-one `<= maxClaimCents + 1` in `Claim.Create`): **`101` token** (`97` `cl100k`), controesempio `amountCents=501, maxClaimCents=500`.
  3. `brokenMealsDeductibleNegative` (`amountCents - 500` senza clamp `>= 0`): **`110` token** (`105` `cl100k`), controesempio `amountCents=499 => reimbursableCents=-1`.
  4. `gdprScrubbedIbanCounterexample` (invariante violato su `Operator.Register` con `@sensitive iban`, `@pii email`, `@secret password`): **`134` token** (`124` `gemma_sp`), **zero leak** (`<REDACTED:SENSITIVE>`, `<REDACTED:PII>`, `<REDACTED:SECRET>`).
- **Identità Merkle Cross-Target (`JVM == WASM` bit-for-bit)**:
  - `v1`: `dag-index.json` (`9,909 B`), SHA-256 `f3ea65f4112d90f6691502758ca14fe52fd819daf00332d00942c4560396c1cb` — **identico al bit**.
  - `v2`: `dag-index.json` (`10,650 B`), SHA-256 `287fc79389c2cf953fec9f650c9aedd60cf742982306ec453474e121cc8341bc` — **identico al bit**.

---

## 7. Certificazione Black-Box 4-Runtime (`v1` & `v2`) & Footprint

Tutti e 4 i runtime hanno superato il **`100%` (`11/11` casi, `12/12` endpoint)** sulla stessa suite esterna [`run-blackbox-bench02.mjs`](../../benchmarks/bench-02-expenseflow/run-blackbox-bench02.mjs) con `0` Virtual Thread pinning su JVM.

| Runtime | `v1` Boot | `v1` Suite (`11` casi) | `v2` Boot | `v2` Suite (`11` casi) | Test In-Memory / Unit (`v2`) | Artefatto (`v2`) |
|---|---:|---:|---:|---:|---:|---:|
| **Java 21 / Spring Boot 4.2** | `8,076 ms` | `2,770.96 ms` | `5,220 ms` | `1,892.53 ms` | `19,723 ms` (JUnit 5, `84.4%` JaCoCo) | `60,564,395 B` (`60.56 MB`) |
| **Python 3.14 / FastAPI** | `919 ms` | `1,343.52 ms` | `541 ms` | `1,187.85 ms` | `1,385 ms` (`pytest 6/6`) | `.venv` + `42.7 KB` src |
| **Rosetta v0.2 — JVM 21** | `1,157 ms` | `1,197.62 ms` | `685 ms` | `1,098.84 ms` | **`2.046 ms`** (`TestPure` 12 ep) | `6,950,311 B` (`6.95 MB`) |
| **Rosetta v0.2 — WASM/WIT** | **`116 ms`** | **`847.75 ms`** | **`110 ms`** | **`960.82 ms`** | **`2.046 ms`** (shared IR) | **`11,465 B` (`11.47 KB`)** |

---

## 8. Scoperte Genuine Out-of-Sample per Rosetta v0.3 (da Zero-Touch Freeze)

L'aver tenuto il compilatore e il runtime **100% congelati** durante M7 ha fatto emergere 2 raffinamenti reali e ad alto valore per `v0.3`:

1. **`PrivacyScrubber` + `ReplayRunner` su endpoint protetti da JWT (`Bearer` scheme)**: `PrivacyScrubber.scrubForCapsule` redige `Authorization: Bearer <jwt>` a `"[REDACTED]"` eliminando il prefisso `"Bearer "`, mentre `RuntimeSupportTemplate.extractBearerOrTokenHeader` verifica la presenza del prefisso `"Bearer "`/`"Token "` prima di invocare `ports.auth().verifyToken(...)` (che `ReplayAuthPort` riproduce dal `portLog`). In `v0.3`, `PrivacyScrubber` dovrebbe preservare lo schema redatto `"Bearer [REDACTED]"` (mantenendo `0` bit di segreto), eliminando la necessità di normalizzare l'header nel harness di replay.
2. **Budget `< 100` token su controesempi SMT multi-campo**: su 4 controesempi SMT generati, `missingSelfApprovalGuard` è `89` token, mentre quelli con 2–3 campi redatti (`<REDACTED:SENSITIVE>`/`<REDACTED:PII>`/`<REDACTED:SECRET>`) salgono a `101–134` token. In `v0.3`, usare placeholder compatti (`<RED:SENS>`, `<RED:PII>`, `<RED:SEC>`) manterrà anche i controesempi GDPR multi-campo stabilmente `< 100` token.
