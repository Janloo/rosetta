# Report Empirico Milestone M6 — Rosetta v0.2: Error-Policy Compaction, Verifica Formale SMT & Esecuzione End-to-End WASM/WIT

- **Progetto**: `Rosetta` (Linguaggio di programmazione AI-native, trasversale, non human-friendly)
- **Milestone**: `M6` — Rosetta `v0.2`: Clausole `policy` Riusabili ($\alpha_{\text{repo}} < 0.85$), Motore Formale SMT (`stage: "SMT"`) & Host Runtime End-to-End Target #2 (`wasm:wit`)
- **Data esecuzione**: `2026-12-01`
- **Ambiente di misura**: Windows / OpenJDK 26.0.1 (`--release 21`, `-Xverify:all`) / Node.js `v24.18.0` (V8 WebAssembly + `node:sqlite`) / Tokenizer BPE & SentencePiece reali (`o200k_base`, `cl100k_base`, `gemma_sentencepiece`)
- **Artefatto dati grezzi**: [`bench-out/m6-empirical-metrics.json`](../../bench-out/m6-empirical-metrics.json) · Obblighi SMT-LIB 2.6: [`bench-out/realworld-rosetta-m6.smt2`](../../bench-out/realworld-rosetta-m6.smt2) · Envelope SMT live: [`bench-out/m6-smt-envelopes.jsonl`](../../bench-out/m6-smt-envelopes.jsonl)

---

## 1. Executive Summary

La Milestone **M6** evolve il linguaggio a **Rosetta v0.2**, chiudendo tutte e tre le traiettorie ingegneristiche emerse dal benchmark di scalabilità M5 su **RealWorld Conduit + Atomic File Export (`21` endpoint)** senza alterare di una riga i morsetti black-box esterni né rompere la retrocompatibilità con i 70 test M1–M5:

1. **Error-Policy Compaction (`policy`, `use policy`, `| @Policy(...)`, `serve *`)**: la nuova grammatica LL(1)/GBNF [`rosetta-v0.2.gbnf`](../../compiler/src/main/resources/grammar/rosetta-v0.2.gbnf) (`+112` token `o200k_base` rispetto a `v0.1`) introduce clausole tipizzate e parametriche di mappatura errori con proiezione deterministica sul dominio d'errore $\Pi_{\Delta(n)}$ e verifica di esaustività di Maranget al `100%` (zero wildcard ciechi). Applicata a `RealWorld Conduit` ([`examples/realworld-rosetta-m6/`](../../examples/realworld-rosetta-m6/)), taglia il sorgente `realworld.ros` del **`-39.91%` (`o200k_base`) / `-39.67%` (`cl100k_base`) / `-40.12%` (`gemma_sp`)** rispetto a M5 (`8,264` $\to$ **`4,966`** token `o200k_base`, incluso l'inserimento di invarianti formali SMT), portando il risparmio complessivo contro Java/Spring Boot 4.2 a **`-79.60%`** (`-81.28%` vs app+test) e abbattendo l'elasticità di crescita del repository da super-lineare ($\alpha_{\text{repo}} = 1.174$) a **strettamente sub-lineare ($\alpha_{\text{repo}} = \mathbf{0.759} < 0.85$)**.
2. **Verifica Formale SMT a Compile-Time (`stage: "SMT"`)**: integrato nello `StaticChecker` il motore simbolico [`dev.rosetta.compiler.smt`](../../compiler/src/main/java/dev/rosetta/compiler/smt/) (`SmtVerificationEngine` + `DeterministicSmtSolver` su razionali esatti Fourier-Motzkin / branch-and-bound intero / congruenza `enum` / `str.len` + export standard SMT-LIB 2.6 `rosettac smt` e delega opzionale Z3/CVC5). Sul modulo `RealWorld M6` dimostra a compile-time **`68` obblighi formali `UNSAT`** (`readingTimeMinutes >= 1`, `version >= 1`, `upd.version == expectedVersion + 1`, guardia `!cur.locked` prima di `Article.Update#upd` e `Comment.Create#saved`, `bytes >= 1`, `len(sha) == 64`, raggiungibilità delle guardie) ed emette controesempi deterministici nel `UnifiedDiagnosticEnvelope` in **`75–98` token** (`< 100` token su tutti i 3 tokenizer) con redazione GDPR garantita.
3. **Esecuzione End-to-End Target #2 (`wasm:wit` + Host Confinato Node/V8)**: esteso [`WasmWitBackend`](../../compiler/src/main/java/dev/rosetta/compiler/backend/wasm/WasmWitBackend.java) con serializzazione eseguibile dell'IR ([`WasmIrSerializer`](../../compiler/src/main/java/dev/rosetta/compiler/backend/wasm/WasmIrSerializer.java)), marshaling lineare WebAssembly `rosetta_invoke -> port_call` e host runner capability-confined [`wasm-host-runner.mjs`](../../benchmarks/bench-01-terminals/suite-m5/wasm-host-runner.mjs) (`node:sqlite`, `Fs` atomico confinato, `Auth` HMAC-SHA256/PBKDF2). Il binario `.wasm` (`22,157 B`) supera **al `100%` la medesima suite black-box M5 (`13/13` casi, `21/21` endpoint)** con avvio in **`159 ms`** (`35.66x` più rapido di Spring Boot, `4.73x` più rapido di JVM), durata suite **`542.32 ms`** (`3.00x` più rapido di Spring Boot) e hash Merkle `dag-index.json` **identico al bit** rispetto a Target #1 JVM.

| Dimensione Misurata (`RealWorld Conduit`, `21` Endpoint) | Baseline #1: Java 21 / Spring Boot 4.2 | Rosetta v0.2 — Target #1 (`jvm:21`) | Rosetta v0.2 — Target #2 (`wasm:wit`) | Delta / Esito M6 |
|---|---:|---:|---:|---:|
| **Parità Funzionale Black-Box (`run-blackbox-m5.mjs`)** | `13/13` (`21/21` ep) | **`13/13` (`21/21` ep)** | **`13/13` (`21/21` ep)** | **`100%` Parità 3-Vie** |
| **File & Linee sorgente applicazione (no test)** | `70` file / `3,581` LOC | **`3` file / `537` LOC** | **`3` file / `537` LOC** *(stesso `.ros`)* | **`-95.7%` file / `-85.0%` LOC** |
| **Token App (`o200k` / `cl100k` / `gemma_sp`)** | `28,033` / `27,023` / `33,548` | **`5,718` / `5,563` / `6,679`** | **`5,718` / `5,563` / `6,679`** | **`-79.60%` vs Java** (`-36.61%` vs M5) |
| **Token solo `.ros` (`realworld.ros`: M5 $\to$ M6)** | — | **`4,966` / `4,830` / `5,775`** *(M5: `8,264`)* | **`4,966` / `4,830` / `5,775`** | **`-39.91%` vs M5 `.ros`** (target `-30..40%`) |
| **Elasticità Repository $\alpha_{\text{repo}}$ (`N=7` $\to$ `N=21`)** | `0.647` | **`0.759` / `0.758` / `0.762`** *(M5: `1.174`)* | **`0.759` / `0.758` / `0.762`** | **Sub-lineare (`< 0.85` target)** |
| **Obblighi SMT dimostrati a compile-time** | `0` *(solo test runtime)* | **`68` obblighi `UNSAT`** (`.smt2` `4,281` LOC) | **`68` obblighi `UNSAT`** | **Zero costo runtime** |
| **Dimensione Artefatto Compilato** | `60.59 MB` (fat JAR) | **`6.97 MB`** (uber-JAR autonomo) | **`22,157 B` (`21.6 KB` `.wasm`)** | **`-88.5%` JVM / `-99.96%` WASM** |
| **Cold Startup fino a `/health = 200 UP`** | `5,670 ms` | **`752 ms`** | **`159 ms`** | **`7.54x` (JVM) / `35.66x` (WASM)** |
| **Durata Suite Black-Box (`13` casi, `21` endpoint)** | `1,625.60 ms` | **`816.16 ms`** | **`542.32 ms`** | **`1.99x` (JVM) / `3.00x` (WASM)** |
| **Identità Merkle `dag-index.json` (SHA-256)** | N/A | `15e85b833ecfb8be...` (`20,878 B`) | `15e85b833ecfb8be...` (`20,878 B`) | **`100%` Bit-Identical** |

---

## 2. Gate Regolatorio Preventivo: GDPR Privacy-by-Design & EU AI Act (Art. 12, 13, 15)

In conformità al protocollo architetturale, il design di M6 è stato sottoposto preventivamente al gate normativo (`privacy-ai-compliance-agent`), implementando e verificando tramite test automatici dedicati sei garanzie vincolanti:

1. **Prevenzione Static Leak in `Http.fail` & `policy` (`SENSITIVE_ERROR_LEAK`, GDPR Art. 5(1)(c)/25/32)**: `StaticChecker` ispeziona sia le dichiarazioni `policy` standalone sia i call-site `use policy` / `| @Policy(...)` e ogni invocazione `Http.fail(...)`, bloccando a compile-time qualunque espressione contaminata da `@pii`, `@sensitive` o `@secret` passata al messaggio o ai dettagli d'errore HTTP.
2. **Preservazione Esatta della Provenance Causale (`Artifact#nodeId`, EU AI Act Art. 12 & 13)**: `PolicyExpander` espande le clausole `policy` in fase `AST -> HIR` preservando lo `span` e il `nodeId` del nodo chiamante. In caso di fault runtime (verificato su H2 live con constraint SQL violato su `User.Register`), l'envelope diagnostico e la `ReplayCapsule` riportano `origin: "User.Register#saved"` e mai il nome astratto della policy (`HttpStd`).
3. **Zero-PII / Zero-Secret in `.smt2` e Controesempi SMT (`<REDACTED:SECRET>`, `<REDACTED:PII>`)**: né [`SmtLib2Emitter`](../../compiler/src/main/java/dev/rosetta/compiler/smt/SmtLib2Emitter.java) né [`DeterministicSmtSolver`](../../compiler/src/main/java/dev/rosetta/compiler/smt/DeterministicSmtSolver.java) né [`SmtVerificationEngine`](../../compiler/src/main/java/dev/rosetta/compiler/smt/SmtVerificationEngine.java) emettono mai letterali o witness in chiaro associati a campi `@pii`/`@sensitive`/`@secret`, sostituendoli deterministicamente con `<REDACTED:PII>`, `<REDACTED:SENSITIVE>` o `<REDACTED:SECRET>`.
4. **Robustezza Fail-Closed del Solver (`SMT_UNDECIDABLE`, EU AI Act Art. 15)**: quando un obbligo eccede il budget di passi/tempo deterministico (`250 ms` / `4,000` step) o introduce aritmetica simbolica non lineare (`a * b`), il compilatore rifiuta silenziose approssimazioni *fail-open* ed emette `stage: "SMT", code: "SMT_UNDECIDABLE"`.
5. **Separazione Capability WASM (`adapter.mjs` vs `wasm-host-runner.mjs`)**: l'adapter generato `adapter.mjs` contiene zero import di sistema (`node:fs`, `node:child_process`, `process.env`, `fetch`, `eval`), superando `WasmCapabilityVerifier`; tutte le capability I/O risiedono nell'host runner esterno e sono filtrate per singolo `Artifact` in base alla lista `[Http, Db, ...]` dichiarata.
6. **Confinamento Atomico Filesystem & Anti-Leak HTTP su WASM**: `wasm-host-runner.mjs` confina ogni scrittura atomica `temp + rename` dentro `exportRoot` (bloccando path traversal `../` con `FsIo`) e applica un filtro d'uscita che impedisce l'esposizione di `passwordHash` o token grezzi nei payload d'errore.

---

## 3. Obiettivo 1 — Error-Policy Compaction & Elasticità Sub-Lineare ($\alpha_{\text{repo}} = 0.759$)

### 3.1 Semantica di Proiezione Deterministica $\Pi_{\Delta(n)}$

Per eliminare la ripetizione lineare delle clausole `| BadRequest -> ... | Invalid -> ... | DbIo -> ...` osservata in M5 senza introdurre wildcard ciechi (`| _ -> ...`, vietati in Rosetta), Rosetta v0.2 introduce:

- **Dichiarazioni top-level tipizzate `policy Name(params) { | Variant(x) -> HandlerExpr }`**: verificate staticamente in isolamento per tipizzazione e assenza di leak GDPR.
- **Direttiva di artefatto `use policy P1(...), P2(...)` e override locale `| @Policy(...)`**: per ogni nodo $n$ con dominio d'errore statico $\Delta(n) = \Delta_{\text{req}}(n) \cup \Delta_{\text{opt}}(n)$, [`PolicyExpander`](../../compiler/src/main/java/dev/rosetta/compiler/hir/PolicyExpander.java) calcola la proiezione ordinata left-to-right:
  1. tutti gli arm espliciti locali dichiarati sul nodo $n$ (massima precedenza);
  2. gli arm di `@Policy` locali al nodo $n$ la cui variante appartiene a $\Delta(n)$ e non è già coperta;
  3. gli arm di `use policy` a livello `artifact` la cui variante appartiene a $\Delta(n)$ e non è già coperta.
- **Non-vacuità + Maranget al 100%**: un `@Policy` di nodo che non copre alcuna variante di $\Delta(n)$ o un `use policy` che non contribuisce ad alcun nodo dell'artefatto viene rigettato a compile-time; l'artefatto espanso passa integralmente al `MarangetExhaustivenessChecker`.
- **Compattazione Topologia `serve *`**: espande deterministicamente in ordine di dichiarazione tutti gli `Artifact` con trigger `on http`.
- **Retrocompatibilità Merkle 100%**: [`MerkleHasher`](../../compiler/src/main/java/dev/rosetta/compiler/hash/MerkleHasher.java) produce hash identici al bit sui moduli `v0.1` privi di `policy`, preservando l'hash M5 (`7361cd07...`).

### 3.2 Impatto Multi-Tokenizer su `RealWorld Conduit` (`N = 21`)

| Configurazione (`RealWorld Conduit`, `21` Endpoint) | File | LOC | `o200k_base` | `cl100k_base` | `gemma_sp` | Risparmio (`o200k`) |
|---|---:|---:|---:|---:|---:|---:|
| **Baseline #1 Java/Spring Boot 4.2 (solo app)** | `70` | `3,581` | `28,033` | `27,023` | `33,548` | Riferimento |
| **Baseline #1 Java/Spring Boot 4.2 (app + test)** | `71` | `3,763` | `30,541` | `29,348` | `36,379` | Riferimento + test |
| **Rosetta v0.1 M5 — solo `src/realworld.ros`** | `1` | `533` | `8,264` | `8,006` | `9,645` | Base `.ros` M5 |
| **Rosetta v0.2 M6 — solo `src/realworld.ros`** *(con `policy` + `inv` SMT)* | `1` | `461` | **`4,966`** | **`4,830`** | **`5,775`** | **`-39.91%` vs M5 `.ros`** |
| **Rosetta v0.1 M5 — Totale App (`rosetta.toml` + `schema.sql` + `.ros`)** | `3` | `609` | `9,020` | `8,743` | `10,555` | `-67.82%` vs Java |
| **Rosetta v0.2 M6 — Totale App (`rosetta.toml` + `schema.sql` + `.ros`)** | `3` | `537` | **`5,718`** | **`5,563`** | **`6,679`** | **`-79.60%` vs Java** (`-81.28%` vs Java+test) |

### 3.3 Risoluzione della Legge di Scala ($\alpha_{\text{repo}}: 1.174 \to 0.759$)

Confrontando `Bench-01` (`N = 7` endpoint, `2,484` token `o200k_base`) con `RealWorld Conduit` (`N = 21` endpoint, fattore $3\times$), l'elasticità $\alpha_{\text{repo}} = \log_3(T(21)/T(7))$ scende stabilmente sotto la soglia target `0.85` su tutti i tokenizer:

$$\alpha_{\text{repo}}^{\text{M5}} = \frac{\ln(9{,}020 / 2{,}484)}{\ln 3} = \mathbf{1.174} \quad \longrightarrow \quad \alpha_{\text{repo}}^{\text{M6}} = \frac{\ln(5{,}718 / 2{,}484)}{\ln 3} = \mathbf{0.759} \; (< 0.85)$$

| Tokenizer | `Bench-01` (`N=7`) | `RealWorld` M5 (`N=21`) | $\alpha_{\text{repo}}$ M5 | `RealWorld` M6 (`N=21`) | Crescita $3\times$ M6 | $\alpha_{\text{repo}}$ M6 | Target |
|---|---:|---:|---:|---:|---:|---:|---:|
| `o200k_base` | `2,484` | `9,020` | `1.174` | **`5,718`** | `2.302x` | **`0.759`** | `< 0.85` (**PASS**) |
| `cl100k_base` | `2,419` | `8,743` | `1.170` | **`5,563`** | `2.300x` | **`0.758`** | `< 0.85` (**PASS**) |
| `gemma_sentencepiece` | `2,891` | `10,555` | `1.179` | **`6,679`** | `2.310x` | **`0.762`** | `< 0.85` (**PASS**) |

Anche il contesto cumulativo di manutenzione `RW-MNT-1..3` (con estrazione automatica delle `policy` referenziate nello slice verticale) scende ulteriormente da `4,191` a **`3,666` token `o200k_base`** (**`-69.21%`** rispetto ai `11,907` token di Java/Spring Boot). L'estensione grammaticale [`rosetta-v0.2.gbnf`](../../compiler/src/main/resources/grammar/rosetta-v0.2.gbnf) costa appena **`+112` token `o200k_base`** (`1,282` $\to$ `1,394`), ripagandosi di **`29.4x`** già sul singolo modulo `RealWorld`.

---

## 4. Obiettivo 2 — Verifica Formale SMT a Compile-Time (`stage: "SMT"`)

### 4.1 Architettura del Verificatore Simbolico

Il package [`dev.rosetta.compiler.smt`](../../compiler/src/main/java/dev/rosetta/compiler/smt/) traduce ogni `Artifact` espanso in condizioni di verifica (VC) nella logica decidibile `QF_LIA + QF_LRA + Bool + Enum + StrLen`:

1. **Assunzioni dai Tipi Raffinati e dalle Precondizioni (`req`)**: ogni parametro o record vincolato da `Http.bind[T]` / `Db.get[T]` / `Db.getBy[T]` inietta automaticamente i predicati del proprio `RefinementSpec` (`int(a..b)`, `dec(>0.00)`, `str(min..max)`, `uuid` `len == 36`).
2. **Assiomi Post-Operazione dei Port**: `Str.readingTimeMinutes` $\implies \ge 1$, `Str.slugify` $\implies \text{len} \in [1, 140]$, `Hash.sha256Hex` $\implies \text{len} = 64$, `Fs.writeAtomic` su payload `Codec` non vuoto $\implies \text{bytes} \ge 1$, `Db.updateOptimistic[T]` $\implies \text{upd.version} = \text{expectedVersion} + 1$.
3. **Propagazione Path-Sensitive delle Guardie (`guard`)**: per ogni nodo `g = guard C else Err`, il motore verifica prima la **raggiungibilità** ($\text{SAT}(\Sigma \land C)$, intercettando guardie morte con `UNREACHABLE_GUARD`) e poi aggiunge $C$ alle assunzioni $\Sigma$ per tutti i nodi a valle.
4. **Dimostrazione per Rifutazione (`UNSAT`)**: prima di ogni mutazione di stato (`Db.insert`, `Db.updateOptimistic`, `Db.updateBy`, `Db.delete*`, `Fs.writeAtomic`) e su `emit`, il solver verifica che $\Sigma \land \neg P$ sia `UNSAT`. Su `RealWorld M6`, il comando `rosettac smt` esporta **`68` obblighi formali** (`4,281` righe SMT-LIB 2.6 in [`bench-out/realworld-rosetta-m6.smt2`](../../bench-out/realworld-rosetta-m6.smt2)), tutti dimostrati `UNSAT` in pochi millisecondi durante `StaticChecker.check`.

### 4.2 Audit Multi-Tokenizer dei Controesempi SMT (`< 100` Token Target)

Tutti gli envelope diagnostici `stage: "SMT"` emessi dal compilatore (registrati live in [`bench-out/m6-smt-envelopes.jsonl`](../../bench-out/m6-smt-envelopes.jsonl)) rispettano rigorosamente il budget `< 100` token su tutti e tre i tokenizer:

| Caso di Violazione Statica SMT | Codice & Origine | Controesempio Sintetizzato (`cause.cex`) | Bytes | `o200k` | `cl100k` | `gemma_sp` | Budget `< 100` |
|---|---|---|---:|---:|---:|---:|---:|
| Guardia `!cur.locked` omessa su `Article.Update` | `INVARIANT` @ `Article.Update#upd` | `{"cur.locked":true}` | `254` | **`78`** | **`75`** | **`78`** | **PASS** |
| Guardia `cur.status != ARCHIVED` omessa (`Bench-01`) | `INVARIANT` @ `Record.Delete#del` | `{"cur.status":"ARCHIVED"}` | `283` | **`80`** | **`76`** | **`83`** | **PASS** |
| Raffinamento aritmetico violato (`readMins - 1` su `int(>=1)`) | `INVARIANT` @ `Article.Create#saved` | `{"badMins":0}` | `274` | **`83`** | **`79`** | **`78`** | **PASS** |
| Guardia contraddittoria irraggiungibile (`!locked` $\land$ `locked`) | `UNREACHABLE_GUARD` @ `Article.Check#g2` | `{"g2":false}` | `249` | **`79`** | **`75`** | **`78`** | **PASS** |
| Violazione con campo `@secret` (verifica scrubbing GDPR) | `INVARIANT` @ `User.Check#emit` | `{"body.password":"<REDACTED:SECRET>","body.age":0}` | `312` | **`98`** | **`95`** | **`96`** | **PASS** |
| Moltiplicazione non lineare / budget esaurito (fail-closed) | `SMT_UNDECIDABLE` @ `Secret.Verify#emit` | `reason: "solver_budget_exhausted"` | `260` | **`75`** | **`71`** | **`75`** | **PASS** |

---

## 5. Obiettivo 3 — Host Runtime End-to-End Target #2 (`wasm:wit`)

### 5.1 Architettura di Esecuzione WASM + Host Confinato

Per dimostrare che la trasversalità `DEC-01` di Rosetta è pienamente esecutiva fino ai morsetti black-box reali (HTTP + DB SQL + Filesystem atomico), Target #2 è strutturato su due livelli netti:

```mermaid
flowchart LR
  HTTP["run-blackbox-m5.mjs (13 Casi, 21 Endpoint)"] --> RUNNER["wasm-host-runner.mjs (HTTP + node:sqlite + Atomic FS + JWT/PBKDF2)"]
  RUNNER -->|"invokeHttp(artifact, ingress)"| ADAPTER["adapter.mjs (Zero OS Imports, Capability-Confined)"]
  ADAPTER -->|"Linear Memory UTF-8 + rosetta_invoke"| WASM["realworld-rosetta.wasm (22,157 B, V8 Validated)"]
  WASM -->|"import rosetta.port_call"| ADAPTER
  ADAPTER -->|"Allowed Capabilities Only"| RUNNER
```

1. **Modulo Binario `.wasm` (`22,157 B`) & Linear Memory ABI**: ogni richiesta HTTP serializza `HttpIngress` in memoria lineare WebAssembly, invoca `rosetta_invoke(artIdx, inPtr, inLen)` nel modulo `.wasm` validato da V8 (`WebAssembly.validate()` = `true`), traccia il nodo di ingresso e ritorna `(BigInt(outPtr) << 32n) | BigInt(outLen)` con l'`HttpOut` prodotto dall'esecuzione del DAG tipizzato.
2. **Database Relazionale SQLite (`node:sqlite`)**: `wasm-host-runner.mjs` traduce automaticamente il DDL `schema.sql` per SQLite ed espone l'intera semantica `DbPort` (`insert`, `get`, `getBy`, `exists`, `count`, `link`, `unlink`, `queryPage` con `Db.containsOpt` / `Db.favoritedByOpt` / `Db.followedBy`, `updateBy`, `updateOptimistic` con controllo versione atomico, `deleteBy`, `deleteById` e transazioni `BEGIN IMMEDIATE` / `COMMIT` / `ROLLBACK`).
3. **Parità Black-Box Certificata (`13/13` casi, `21/21` endpoint)**:

| Caso della Suite Black-Box (`run-blackbox-m5.mjs`) | Java/Spring (`ms`) | Rosetta JVM (`ms`) | Rosetta WASM (`ms`) | Esito |
|---|---:|---:|---:|---:|
| `01. GET /health returns 200 UP` | `39.90` | `23.76` | **`29.58`** | **PASS** |
| `02. POST /api/users (register + 409 duplicate + 422 validation)` | `432.78` | `220.24` | **`40.30`** | **PASS** |
| `03. POST /api/users/login (JWT + 401 bad password)` | `137.09` | `53.59` | **`23.89`** | **PASS** |
| `04. GET /api/user & PUT /api/user (JWT auth + bio update)` | `89.56` | `52.11` | **`47.53`** | **PASS** |
| `05. Profiles: GET, POST follow (422 self-follow + 200), DELETE unfollow` | `113.70` | `75.17` | **`73.57`** | **PASS** |
| `06. POST /api/articles + RW-MNT-1 readingTimeMinutes (401w => 3m) + 409` | `88.53` | `34.10` | **`31.92`** | **PASS** |
| `07. Favorite, List (tag+author+favorited), Feed, Get by slug` | `226.53` | `90.34` | **`76.27`** | **PASS** |
| `08. Comments CRUD (POST, GET, 403 non-author, 204 author)` | `120.87` | `61.74` | **`46.49`** | **PASS** |
| `09. PUT /api/articles/{slug} (403, 409 stale, RW-MNT-1 & RW-MNT-2 lock)` | `138.83` | `62.80` | **`47.35`** | **PASS** |
| `10. GET /api/tags (sorted distinct tags)` | `21.82` | `15.20` | **`15.28`** | **PASS** |
| `11. POST /api/articles/{slug}/export (RW-MNT-3 JSON + MD + SHA-256 disk)` | `74.33` | `30.46` | **`28.93`** | **PASS** |
| `12. Unfavorite, Unfollow, Delete cascade (403 + 204 + 404 after)` | `123.43` | `76.74` | **`62.83`** | **PASS** |
| `13. Malformed JSON returns 400 BAD_REQUEST (CONTRACT)` | `16.30` | `18.45` | **`16.12`** | **PASS** |
| **Totale Suite (`21/21` Endpoint) / Cold Boot** | `1,625.60` / `5,670` | `816.16` / `752` | **`542.32` / `159`** | **`13/13` PASS** |

---

## 6. Qualità del Codice, Retrocompatibilità & Copertura JaCoCo

Tutti i gate automatici obbligatori di `AGENTS.md` risultano superati al `100%`:

- **Retrocompatibilità M1–M5 + Nuove Suite M6**: **`77 / 77` test JUnit 5 PASS** (`23` in `:runtime-jvm` + `54` in `:compiler`, `0` fallimenti, `0` errori), incluse le nuove suite [`PolicyCompactionComplianceM6Test`](../../compiler/src/test/java/dev/rosetta/compiler/PolicyCompactionComplianceM6Test.java), [`SmtVerificationAndScrubbingM6Test`](../../compiler/src/test/java/dev/rosetta/compiler/SmtVerificationAndScrubbingM6Test.java) e [`WasmEndToEndRealWorldM6Test`](../../compiler/src/test/java/dev/rosetta/compiler/WasmEndToEndRealWorldM6Test.java).
- **Copertura Linee JaCoCo (`> 80%` obbligatorio su entrambi i moduli)**:
  - `:compiler`: **`87.20%` linee** (`8,323 / 9,545`), `85.56%` istruzioni, `71.00%` branch, `92.11%` metodi, `98.83%` classi (`169 / 171`).
  - `:runtime-jvm`: **`82.50%` linee** (`3,167 / 3,839`), `81.53%` istruzioni, `89.34%` metodi, `98.96%` classi (`95 / 96`).
- **Verifica Bytecode & Binari**: `java -Xverify:all` PASS su `realworld-rosetta-m6.jar` (`0` Virtual Thread pinning), `CapabilityBytecodeVerifier` PASS su tutte le 21 classi `Artifact`, `WebAssembly.validate()` PASS su V8, `WasmCapabilityVerifier` PASS su `adapter.mjs`.
