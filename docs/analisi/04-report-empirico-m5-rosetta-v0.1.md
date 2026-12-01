# Report Empirico M5 — Scalata a Livello 2 (`RealWorld Conduit`, 21 Endpoint), Bridge Polyglot (`npm`/`PyPI`/`WIT`) & Target #2 (`WASM/WIT`)

- **Progetto**: `Rosetta` (v0.1 — Milestone `M5`)
- **Data certificazione**: `2026-11-28`
- **Artefatto JSON grezzo**: [`bench-out/m5-empirical-metrics.json`](../../bench-out/m5-empirical-metrics.json)
- **Precedenti**: [`01-analisi-rosetta-v0.1.md`](01-analisi-rosetta-v0.1.md) · [`02-specifica-m2-rosetta-v0.1.md`](02-specifica-m2-rosetta-v0.1.md) · [`03-report-empirico-m4-rosetta-v0.1.md`](03-report-empirico-m4-rosetta-v0.1.md)

---

## 1. Sintesi Esecutiva (Risultati Certificati)

Milestone **M5** ha sottoposto **Rosetta** a due prove architetturali decisive per dimostrarne la maturità oltre un servizio di Livello 1:

1. **Scalata a Livello 2 (`RealWorld Conduit + Atomic File Export`, `N = 21` endpoint, `3x` rispetto a `Bench-01` `N = 7`)** con autenticazione JWT HMAC-SHA256, hashing password PBKDF2-SHA256, relazioni M:N (`follows`, `favorites`), feed personalizzato, commenti con ownership check, paginazione/filtri composti, optimistic locking ed evoluzione `v0.1 -> v0.2` via 3 task di manutenzione (`RW-MNT-1` `readingTimeMinutes`, `RW-MNT-2` guardia `locked` `409 ARTICLE_LOCKED` cross-artifact, `RW-MNT-3` export `MARKDOWN` YAML frontmatter + `checksumSha256`).
2. **Trasversalità Reale (`DEC-01` & `DEC-06`)**: estensione di `ForeignRegistry` con **Polyglot Bridges #2–#4** (`npm` `.d.ts`, `pypi` `.pyi`, `wasm:wit` `.wit`) ed emissione del **Target #2 (`WasmWitBackend`)** con binario `.wasm` validato nativamente da V8 (`WebAssembly.validate() === true`), adattatore ES Module confinato per capability (`WasmCapabilityVerifier`) e identità crittografica byte-per-byte del `dag-index.json` Merkle tra JVM Target #1 e WASM Target #2.

| Dimensione Misurata (`N = 21` RealWorld Conduit `v0.2`) | Baseline #1 (`Java 21 / Spring Boot 4.2.0`) | **Rosetta v0.1 (`JVM 21 Target #1`)** | Differenziale |
|---|---|---|---|
| **Parità Black-Box ("Human at the Terminals")** | `13/13` casi · **`21/21` endpoint PASS** | `13/13` casi · **`21/21` endpoint PASS** | **Parità 100%** |
| **Footprint App `v0.2` (senza test)** | `70` file · `3,581` LOC · `28,033` `o200k` / `27,023` `cl100k` / `33,548` `gemma_sp` | `3` file · `609` LOC · **`9,020` `o200k` / `8,743` `cl100k` / `10,555` `gemma_sp`** | **`-67.82%` / `-67.65%` / `-68.54%`** |
| **Footprint App `v0.2` (con test)** | `71` file · `3,763` LOC · `30,541` `o200k` / `29,348` `cl100k` / `36,379` `gemma_sp` | **`9,020` `o200k` / `8,743` `cl100k` / `10,555` `gemma_sp`** (`TestPure` zero-boiler) | **`-70.47%` / `-70.21%` / `-70.99%`** |
| **Contesto Manutenzione `RW-MNT-1..3` (`T_context_read`)** | `11,907` `o200k` / `11,411` `cl100k` / `14,159` `gemma_sp` (`14` file app toccati) | **Pure Slices**: **`4,191` / `4,071` / `4,850`** · **Tier-0 Index + Slices**: **`5,706` / `5,577` / `6,656`** | **`-64.80%`** pure · **`-52.08%`** con Tier-0 |
| **Output Modifica `RW-MNT-1..3` (`T_edit_output`)** | `4,258` `o200k` / `4,110` `cl100k` / `5,071` `gemma_sp` (unified diff `-U3`) | **`1,427` `o200k` / `1,404` `cl100k` / `1,622` `gemma_sp`** (`18` op NDJSON + SQL diff) | **`-66.49%` / `-65.84%` / `-68.01%`** |
| **Localizzazione Media Contesto / Task ($\lambda_{\text{ctx}}$)** | `N=7`: `28.52%` $\to$ `N=21`: `14.59%` (`11,907` tok) | **`N=7`: `31.19%` $\to$ `N=21`: `16.01%`** (`21.80%` con Tier-0, `4,191` tok) | **Dimezzata al triplicare di `N` ($\alpha = 0.657$)** |
| **Avvio Cold Boot Uber-JAR (`/health UP`)** | `5,670 ms` (`60.59 MB` uber-JAR) | **`892 ms`** (`6.97 MB` uber-JAR, `-Xverify:all`, `0` VT pinning) | **`6.36x` più veloce · `8.7x` più compatto** |
| **Durata Suite Black-Box (21 endpoint live)** | `1,625.60 ms` | **`748.37 ms`** | **`2.17x` più veloce** |
| **Suite Core Logica (`TestPure` 21 endpoint)** | `~30 s` Gradle+SpringBootTest+H2+Flyway | **`74.02 ms` cold / `6.47 ms` warm** (`TestPure` puro in memoria) | **`> 4,000x` speedup warm** |
| **Target #2 WASM/WIT (`realworld-rosetta.wasm`)** | n/a (legato a JVM/Spring) | **`22,149 B`** (`.wasm` `V8 WebAssembly.validate=true`), `dag-index.json` **100% identico** a JVM | **Multi-target reale certificato** |

---

## 2. Gate Obbligatorio di Conformità GDPR & EU AI Act (Fase 2)

Prima della scrittura di codice applicativo, `privacy-ai-compliance-agent` ha congelato i seguenti controlli vincolanti (tutti verificati da unit test e dalla suite black-box M5):

1. **Classificazione dei dati personali (GDPR Art. 4, 5, 25, 32)**:
   - `User.email`: `@pii` (bloccato staticamente da `StaticChecker` in path/query URL).
   - `User.username`: `@pseudo` (identificatore pseudonimo consentito in URL `/api/profiles/{username}` ma oscurato automaticamente da `PrivacyScrubber` in tutti i trace e `ReplayCapsule` come `[REDACTED:PSEUDO]`).
   - `User.passwordHash`, `Auth.hashPassword`, `Auth.issueToken`, `RegisterUserReq.password`, `LoginReq.password`: `@secret` con propagazione automatica `$self = SECRET` in `LirModule` (tainting verso trace/log/capsule bloccato a compile-time e runtime).
2. **Prevenzione Leak HTTP & Stack-Trace**:
   - `StandardHttpPort` gestisce esplicitamente `401` (`UNAUTHORIZED`/`INVALID_CREDENTIALS`) e `403` (`FORBIDDEN_AUTHOR`/`FORBIDDEN_COMMENT`) applicando un filtro regex anti-leak su JWT (`eyJ...`) e hash PBKDF2/SHA256 in ogni corpo errore.
   - `StaticChecker` esteso per verificare anche i parametri `query.*` contro annotazioni `@pii`/`@sensitive`/`@secret`.
   - `ExtPortAdapter` sanitizza i messaggi di eccezioni esterne prima di emettere `Outcome.Err("ExtErr")`.
3. **Confinamento Capability Multi-Target & EU AI Act Art. 12 (Traceability)**:
   - `WasmCapabilityVerifier` analizza la sezione `import` del binario `.wasm` e il manifest di `adapter.mjs`, respingendo qualsiasi modulo che importi capability non dichiarate nell'header dell'artifact.
   - Identità crittografica deterministica `dag-index.json` (SHA-256 `7361cd07b54abdce34831111b79cfd111654e2d7dbf5a7fcd55e6a01e407d6e4`) garantita tra Target #1 JVM e Target #2 WASM/WIT per tracciabilità auditabile AI Act Art. 12.

---

## 3. Benchmark Livello 2: `RealWorld Conduit + File Export` (`N = 21` Endpoint)

### 3.1 Perimetro Funzionale (21 Endpoint + 3 Manutenzioni `RW-MNT-1..3`)

- **Sistema & Auth (`5` endpoint)**: `GET /health`, `POST /api/users`, `POST /api/users/login`, `GET /api/user`, `PUT /api/user`.
- **Profili & Social Graph (`3` endpoint)**: `GET /api/profiles/{username}`, `POST /api/profiles/{username}/follow` (con guardia `422 SELF_FOLLOW_FORBIDDEN`), `DELETE /api/profiles/{username}/follow`.
- **Articoli, Feed & Preferiti (`8` endpoint)**: `POST /api/articles`, `GET /api/articles` (filtri composti `tag`, `author`, `favorited` + paginazione deterministica `created_at DESC, id ASC`), `GET /api/articles/feed`, `GET /api/articles/{slug}`, `PUT /api/articles/{slug}` (ownership `403` + optimistic lock `409`), `DELETE /api/articles/{slug}` (cancellazione transazionale in cascata di commenti e preferiti), `POST /api/articles/{slug}/favorite`, `DELETE /api/articles/{slug}/favorite`.
- **Commenti, Tag & Export (`5` endpoint)**: `POST /api/articles/{slug}/comments`, `GET /api/articles/{slug}/comments`, `DELETE /api/articles/{slug}/comments/{id}` (ownership `403`), `GET /api/tags` (distinti ordinati lessicograficamente), `POST /api/articles/{slug}/export` (scrittura atomica temp+fsync+rename).
- **Evoluzione `v0.1 -> v0.2` (`RW-MNT-1..3`)**:
  - `RW-MNT-1`: campo derivato `readingTimeMinutes = max(1, ceil(wordCount(body) / 200))` su `Article`, popolato in `Article.Create` e ricalcolato in `Article.Update` (`5` op NDJSON in `rw-mnt-1-reading-time.ndjson`).
  - `RW-MNT-2`: campo `locked: bool = false` su `Article`, opt-in su `UpdateArticleReq`, e guardia `409 ARTICLE_LOCKED` (`INVARIANT`) su `Article.Update` e `Comment.Create` (`6` op NDJSON in `rw-mnt-2-locked-guard.ndjson`).
  - `RW-MNT-3`: nuovo formato `ExportFormat.MARKDOWN` (YAML frontmatter deterministico + Markdown) e `checksumSha256` (esadecimale 64 char) su `ExportArticleRes` (`7` op NDJSON in `rw-mnt-3-markdown-sha256.ndjson`).

### 3.2 Verifica Black-Box ("Human at the Terminals") & Performance Runtime

La medesima suite agnostica [`suite-m5/run-blackbox-m5.mjs`](../../benchmarks/bench-01-terminals/suite-m5/run-blackbox-m5.mjs) orchestrata da [`suite-m5/run-target-m5.mjs`](../../benchmarks/bench-01-terminals/suite-m5/run-target-m5.mjs) ha validato entrambi i fat JAR su database H2 isolato e directory export dedicata:

| Target | JAR Size | Cold Boot (`/health`) | Durata Suite 21 Endpoint | Casi / Endpoint | VT Pinning | Esito |
|---|---:|---:|---:|---:|---:|---|
| `realworld-rosetta-m5` (`JVM 21 -Xverify:all`) | **`6.97 MB`** (`6,967,735 B`) | **`892 ms`** | **`748.37 ms`** | `13/13` · `21/21` | **`0`** | **PASS** |
| `baseline-java-spring-realworld-m5` (`Spring Boot 4.2.0`) | `60.59 MB` (`60,592,009 B`) | `5,670 ms` | `1,625.60 ms` | `13/13` · `21/21` | `0` | **PASS** |

Inoltre, l'applicazione sequenziale delle `18` operazioni NDJSON su `examples/realworld-rosetta/src/realworld.ros` (`v0.1`) riproduce **byte-per-byte** `examples/realworld-rosetta-m5/src/realworld.ros` (`v0.2`), certificata in [`RealWorldRosettaM5VerificationTest.java`](../../compiler/src/test/java/dev/rosetta/compiler/RealWorldRosettaM5VerificationTest.java) con suite pure-effect `TestPure` in **`74.023 ms` cold / `6.474 ms` warm** su tutti i 21 endpoint.

### 3.3 Copertura Unit Test & JaCoCo (Gate Qualità)

| Modulo | Test JUnit 5 | JaCoCo Linee | JaCoCo Istruzioni | JaCoCo Branch |
|---|---:|---:|---:|---:|
| `:runtime-jvm` | `23/23` PASS | **`82.50%`** (`3,167/3,839`) | `81.53%` | `63.09%` |
| `:compiler` | `47/47` PASS | **`88.00%`** (`6,153/6,992`) | `86.38%` | `71.51%` |
| `baseline-java-spring-realworld` (`v0.1`) | `1/1` IT (21 endpoint) PASS | `75.05%` (`686/914`) | `70.79%` | `36.90%` |
| `baseline-java-spring-realworld-m5` (`v0.2`) | `1/1` IT (21 endpoint + `RW-MNT-1..3`) PASS | `74.76%` (`708/947`) | `71.07%` | `37.88%` |

---

## 4. Audit Multi-Tokenizer & Curva di Scalabilità Sub-Lineare ($N = 7 \to N = 21$)

### 4.1 Footprint Completo a `N = 21` (`o200k_base`, `cl100k_base`, `gemma_sentencepiece`)

| Stack / Versione (`N = 21`) | File | LOC | `o200k_base` | `cl100k_base` | `gemma_sp` | Risparmio vs Java |
|---|---:|---:|---:|---:|---:|---:|
| Java/Spring `v0.1` (app) | `68` | `3,479` | `27,212` | `26,190` | `32,554` | — |
| Java/Spring `v0.2 M5` (app) | `70` | `3,581` | `28,033` | `27,023` | `33,548` | — |
| Java/Spring `v0.2 M5` (app + test) | `71` | `3,763` | `30,541` | `29,348` | `36,379` | — |
| **Rosetta `v0.1` (app)** | **`3`** | **`595`** | **`8,724`** | **`8,449`** | **`10,212`** | **`-67.94%` / `-67.74%` / `-68.63%`** |
| **Rosetta `v0.2 M5` (app)** | **`3`** | **`609`** | **`9,020`** | **`8,743`** | **`10,555`** | **`-67.82%` / `-67.65%` / `-68.54%`** (vs app) · **`-70.47%`** (vs app+test) |

### 4.2 Costo Evoluzione `RW-MNT-1..3` (Per Task e Cumulativo)

| Task / Metrica (`N = 21`) | Scope / Ops | `o200k_base` | `cl100k_base` | `gemma_sp` |
|---|---|---:|---:|---:|
| **Rosetta Tier-0 Route Index** (`rosettac index`, 21 rotte) | `22` righe (`1,463 B`) | `505` | `502` | `602` |
| Rosetta `RW-MNT-1` Contesto (Pure Slice / Tier-0+Slice) | `6` decl + `schema.sql` | `1,971` / `2,476` | `1,917` / `2,419` | `2,301` / `2,903` |
| Rosetta `RW-MNT-2` Contesto (Pure Slice / Tier-0+Slice) | `7` decl (`Article.Update`, `Comment.Create`) | `1,516` / `2,021` | `1,471` / `1,973` | `1,741` / `2,343` |
| Rosetta `RW-MNT-3` Contesto (Pure Slice / Tier-0+Slice) | `5` decl (`Article.Export`) | `704` / `1,209` | `683` / `1,185` | `808` / `1,410` |
| **Rosetta Cumulativo `T_context_read` (Pure Slices)** | `3` task | **`4,191`** (`-64.80%`) | **`4,071`** (`-64.32%`) | **`4,850`** (`-65.75%`) |
| **Rosetta Cumulativo `T_context_read` (Tier-0 + Slices)** | `3` task (discovery incluso) | **`5,706`** (`-52.08%`) | **`5,577`** (`-51.13%`) | **`6,656`** (`-52.99%`) |
| **Java/Spring Cumulativo `T_context_read` (app)** | `14` file modificati | `11,907` | `11,411` | `14,159` |
| **Rosetta Cumulativo `T_edit_output` (NDJSON + SQL diff)** | `18` op NDJSON (`841` tok) + SQL (`586` tok) | **`1,427`** (`-66.49%`) | **`1,404`** (`-65.84%`) | **`1,622`** (`-68.01%`) |
| **Java/Spring Cumulativo `T_edit_output` (unified diff `-U3`)** | `14` file app (diff `-U3`) | `4,258` | `4,110` | `5,071` |
| Java/Spring `T_edit_output` (full rewrite file modificati) | `14` file app | `12,728` | `12,244` | `15,153` |

### 4.3 Legge Empirica di Scalabilità ($N = 7$ `Bench-01` $\to$ $N = 21$ `RealWorld Conduit`, fattore $3.0\times$)

Definita l'elasticità di scala $\alpha = \log_3\!\left(\frac{T(21)}{T(7)}\right)$ (dove $\alpha = 0$ indica costo costante $O(1)$, $0 < \alpha < 1$ crescita **sub-lineare**, $\alpha = 1$ crescita lineare $O(N)$) e il rapporto medio di localizzazione per task $\lambda_{\text{ctx}}(N) = \frac{T_{\text{ctx,cum}}(N)/3}{T_{\text{repo,v1}}(N)}$:

| Dimensione (`o200k_base`) | `N = 7` (`Bench-01`) | `N = 21` (`RealWorld`) | Rapporto `T(21)/T(7)` | Elasticità $\alpha = \log_3$ | Interpretazione |
|---|---:|---:|---:|---:|---|
| **Rosetta `T_context_read` (Pure Vertical Slice)** | `2,036` | **`4,191`** | **`2.058x`** | **`0.657`** | **Sub-lineare** ($\alpha < 1$); `RW-MNT-3` su singolo artifact = soli `704` tok (`8.1%` del repo) |
| **Rosetta `T_context_read` (Tier-0 Index + Slice)** | `2,036` | **`5,706`** | **`2.803x`** | **`0.938`** | **Sub-lineare** anche includendo l'indice intero di tutte le 21 rotte ad ogni task |
| **Rosetta `T_edit_output` (NDJSON + SQL diff)** | `1,132` | **`1,427`** | **`1.261x`** | **`0.211`** | **Quasi costante $O(1)$**: l'output di modifica scala pochissimo con `N` |
| **Localizzazione media $\lambda_{\text{ctx}}(N)$ (Rosetta)** | `31.19%` | **`16.01%`** (`21.80%` con Tier-0) | `0.513x` | — | **Dimezzata al triplicare degli endpoint**: al crescere del repo la frazione letta tende a $O(1/N)$ |
| Java/Spring `T_context_read` (changed app files) | `10,540` | `11,907` | `1.130x` | `0.111` | Overhead fisso già enorme a `N = 7`; a `N = 21` resta **`2.84x`** superiore a Rosetta Pure Slice (`2.09x` vs Tier-0+Slice) |
| **Rosetta Repo `v0.2` (app)** | `2,484` | `9,020` | `3.631x` | `1.174` | **Evidenza di miglioramento per M6** (vedi §4.4) |
| Java/Spring Repo `v0.2` (app) | `13,774` | `28,033` | `2.035x` | `0.647` | Ancora **`3.11x`** più grande di Rosetta a `N = 21` |

### 4.4 Analisi Critica & Opportunità di Ottimizzazione Emersa per `M6`

L'analisi trasparente dei numeri reali mette in evidenza un'opportunità architetturale concreta per **Rosetta v0.2 (`M6`)**:
- Nel passaggio da `N = 7` (`Bench-01`) a `N = 21` (`RealWorld Conduit`), il file `.ros` completo è cresciuto di `3.63x` (`2,484 -> 9,020` token, $\alpha_{\text{repo}} = 1.174$) perché:
  1. `RealWorld` ha introdotto auth JWT e ownership/not-found guard ripetute in 15+ artifact;
  2. In `Rosetta v0.1`, le clausole di mappatura HTTP standard (`| BadRequest(msg) -> Http.fail(...)`, `| Invalid(errors) -> Http.fail(...)`, `| DbIo(msg) -> Http.fail(...)`, `| Unauthorized(msg) -> Http.fail(...)`) sono esplicitate per esteso in ogni nodo.
- **Impatto stimato in M6**: introdurre **policy di mappatura errori riusabili e tipizzate** (es. `policy HttpStdErrors` richiamabile via `| @HttpStdErrors` mantenendo la totalità statica di Maranget) ridurrebbe la dimensione di ogni artifact di un ulteriore **`30–40%`**, portando sia il footprint globale sia il contesto `T_context_read` ancora più in basso (`~5,500` tok totali per 21 endpoint).

---

## 5. Polyglot Dependency Bridges (`DEC-06`) & Target #2 WASM/WIT (`DEC-01`)

### 5.1 Polyglot Dependency Bridges #1–#4

Tutti e 4 i bridge condividono la medesima semantica di sanitizzazione al confine (`null/undefined/None -> opt<T>`, eccezioni/SQLSTATE/errno -> `ExtErr` tipizzato) e sono invocabili direttamente via `rosettac stub <ecosystem>`:

| Bridge | Ecosistema | Harvester Implementato | Artefatto Input | Verifica |
|---|---|---|---|---|
| **Bridge #1** | **Maven / JVM** | `MavenBridgeHarvester` (`M2`) | `.jar` / `.pom` (JVM reflection/bytecode) | Verificato M2–M5 (`JdbcDb`, `NioFs`, `JwtAuth`) |
| **Bridge #2** | **npm / TypeScript** | [`NpmBridgeHarvester.java`](../../compiler/src/main/java/dev/rosetta/compiler/bridge/npm/NpmBridgeHarvester.java) | `.d.ts` TypeScript declarations (`package.json`) | Verificato in [`PolyglotBridgesAndWasmTargetM5Test.java`](../../compiler/src/test/java/dev/rosetta/compiler/PolyglotBridgesAndWasmTargetM5Test.java) (`nullable -> opt`, `Promise<T> -> T`, `| ExtErr`) |
| **Bridge #3** | **PyPI / Python** | [`PypiBridgeHarvester.java`](../../compiler/src/main/java/dev/rosetta/compiler/bridge/pypi/PypiBridgeHarvester.java) | `.pyi` PEP-484 type stubs | Verificato (`Optional[T] / T \| None -> opt`, `dict`/`list` tipizzati, `| ExtErr`) |
| **Bridge #4** | **WASM Component Model** | [`WitBridgeHarvester.java`](../../compiler/src/main/java/dev/rosetta/compiler/bridge/wit/WitBridgeHarvester.java) | `.wit` interface definitions | Verificato (`option<T> -> opt`, `result<T, E> -> T \| ExtErr`, `record` -> `schema`) |

### 5.2 Target #2: `WasmWitBackend` (`wasm:wit` & `js:esm`)

Compilando lo **stesso identico** `examples/realworld-rosetta-m5/src/realworld.ros` con `rosettac compile --target wasm:wit` (senza modificare una sola riga del sorgente `.ros`), [`WasmWitBackend.java`](../../compiler/src/main/java/dev/rosetta/compiler/backend/wasm/WasmWitBackend.java) emette:

| File Emesso (`bench-out/realworld-rosetta-m5-wasm/`) | Dimensione | Ruolo & Verifica |
|---|---:|---|
| `realworld-rosetta.wasm` | **`22,149 B`** | Modulo binario WebAssembly MVP reale; **`WebAssembly.validate(bytes) === true` su Node/V8** |
| `realworld-rosetta.wit` | `3,811 B` | Interfaccia Component Model WIT per tutti i 21 artifact + capability imports |
| `realworld-rosetta.wat` | `6,510 B` | Rappresentazione testuale WebAssembly auditabile |
| `adapter.mjs` | `26,371 B` | Host adapter ES Module capability-confined, verificato da [`WasmCapabilityVerifier.java`](../../compiler/src/main/java/dev/rosetta/compiler/backend/wasm/WasmCapabilityVerifier.java) |
| `dag-index.json` | `20,878 B` | Indice Merkle-DAG **100% byte-identico** al target JVM 21 (`sha256: 7361cd07...`) |
| `schema.sql` | `2,020 B` | DDL SQL sintetizzato identico al target JVM 21 |

---

## 6. Conclusione & Prossimi Passi (`M6`)

Milestone **M5** certifica che **Rosetta**:
1. Scala in modo pulito a **21 endpoint enterprise reali** (auth JWT, social graph M:N, paginazione/filtri composti, optimistic lock, cancellazione in cascata, export atomico JSON/Markdown con SHA-256) mantenendo **100% di parità black-box** con Spring Boot 4.2, **`-67.8%` di token app**, **`-64.8%` di contesto manutenzione** (`-52.1%` con Tier-0 index), **`-66.5%` di token di modifica**, avvio **`6.36x` più rapido** e test puri `TestPure` in **`6.47 ms` warm**.
2. Dimostra la propria natura **trasversale** con **4 Polyglot Bridges** funzionanti (`maven`, `npm`, `pypi`, `wasm:wit`) e un **Target #2 WebAssembly/WIT reale** validato da V8 con identità Merkle cross-target.
3. Fornisce una chiara direzione scientifica per **M6**: (a) clausole/policy di errore riusabili (`@HttpStdErrors`) per comprimere la ripetitività dei 21 artifact; (b) verifica formale SMT reale (Z3/CVC5) integrata nello `StaticChecker` per dimostrare invarianti aritmetici e state-machine a compile-time; (c) runtime WASM/Component Model end-to-end sui morsetti HTTP/DB/FS di `RealWorld Conduit`.
