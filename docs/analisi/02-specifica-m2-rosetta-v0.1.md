# Specifica Tecnica Congelata M2 — Rosetta v0.1 (Linguaggio, Grammatica, IR, Runtime JVM & Compliance)

> **Stato documento**: `Congelato per Milestone M2` (`2026-11-24`)  
> **Allineamento**: [`PROJECT-STATE.md`](../../PROJECT-STATE.md) (`DEC-01`..`DEC-08`), [`01-analisi-rosetta-v0.1.md`](01-analisi-rosetta-v0.1.md), [`bench-01-openapi.yaml`](../../benchmarks/bench-01-terminals/spec/bench-01-openapi.yaml), [`failure-matrix.json`](../../benchmarks/bench-01-terminals/spec/failure-matrix.json)

---

## 1. Regole Lessicali & Token Ergonomics (Multi-Tokenizer `o200k` / `cl100k` / `gemma_sp`)

Per evitare il *code-golf trap* e massimizzare `pass@1` e densità informativa:

1. **Keyword a singolo token (`1/1/1`)**:
   `module`, `schema`, `port`, `artifact`, `topology`, `enum`, `union`, `op`, `from`, `on`, `http`, `call`, `req`, `ens`, `inv`, `guard`, `else`, `emit`, `bind`, `target`, `serve`, `if`, `then`, `match`, `fn`.
2. **Tipi primitivi minuscoli (`1/1/1`)**:
   `str`, `int`, `dec`, `bool`, `uuid`, `time`, `bytes`, `unit`, `list`, `opt`, `map`, `page`, `pick`, `omit`, `extend`.
3. **Operatori canonici (`1/1/1`, zero sigilli multi-token)**:
   `->`, `..`, `...`, `==`, `!=`, `<=`, `>=`, `<`, `>`, `&&`, `||`, `!`, `~`, `@`. Vietati `|>` e `~>` (frammentati su BPE/SentencePiece) e slot De Bruijn.
4. **Forma Canonica Unica (`1 intento = 1 forma`)**:
   - Ordine fisso delle sezioni nel modulo `.ros`: `module` $\rightarrow$ `schema*` $\rightarrow$ `port*` $\rightarrow$ `artifact*` $\rightarrow$ `topology*`.
   - Indentazione fissa a `2` spazi, zero punto-e-virgola, zero virgole finali, stringhe letterali UTF-8 senza interpolazione magica, regex esplicite `~"..."`.
   - Proiezione empirica su `Bench-01` completo (6 endpoint + `/health` + config + SQL): **`3,427` `o200k` / `3,385` `cl100k` / `3,978` `gemma_sp`** (**`-72.2%`** vs Baseline #1 Java/Spring `12,318`).

---

## 2. Modello Semantico a 4 Costrutti (`Schema`, `Port`, `Artifact`, `Topology`)

### 2.1 `Schema` (Algebra dei Tipi, Refinement & Privacy Tags)

- **Annotazioni di campo e schema**:
  - Persistenza e linearità: `@table("records")`, `@pk`, `@unique("uq_records_code")`, `@linear`.
  - **Privacy-by-Design (GDPR Art. 25 & Art. 9)**: `@pii`, `@sensitive` (dati sanitari Art. 9), `@secret`, `@pseudo`.
- **Refinement tipizzati inline**:
  - `str(1..32, ~"^[A-Za-z0-9._-]+$")`, `str(1..120, ~".*\\S.*")`, `dec(>0)`, `int(>=0)`, `int(>=1)`, `int(1..100)`.
- **Algebra dei record chiusi (`additionalProperties: false` di default)**:
  - `schema RecordStatus = enum[DRAFT, ACTIVE, ARCHIVED]`
  - `schema CreateReq = pick[Record, code, title, amount]`
  - `schema UpdateReq = extend[pick[Record, title, amount, status], { expectedVersion: int(>=1) }]`
  - Zero `null`: l'assenza di valore è rappresentata esclusivamente da `opt[T]` (`Some(v) | None`).

### 2.2 `Port` & Polyglot Dependency Bridge (`DEC-06`)

Ogni operazione esterna o fallibile attraversa un `Port` dichiarando il tipo `Ok` e l'unione chiusa degli errori (`! V1 | V2`):

- **Standard Capability Ports trasversali**:
  - `Http`: `bind`, `bindOpt`, `reply`, `empty`, `fail`
  - `Db`: `insert`, `get`, `queryPage`, `updateOptimistic`, `deleteById`, `txBegin`, `txCommit`
  - `Fs`: `writeAtomic`
  - `Clock`: `now` · `Id`: `uuid` · `Hash`: `sha256Hex`
- **Foreign Ecosystem Ports (`Bridge #1 Maven/JVM`)**:
  `port PdfLib from "maven:org.example:pdf:1.0.0" { op render(data: bytes) -> bytes ! ExtErr(kind: str, msg: str) }`
  - `MavenBridgeHarvester` ispeziona i `.jar` tramite ASM `ClassReader` e genera `CapabilityStub` compatti per i soli metodi referenziati.
  - `ExtPortAdapter` impone sanitizzazione totale al confine: `null -> opt.None`, qualsiasi `Throwable` $\rightarrow$ variante `ExtErr` tipizzata senza mai propagare eccezioni grezze nel grafo Rosetta.

### 2.3 `Artifact` (Dataflow + Effect DAG SSA)

- **Anatomia**:
  - Header esplicito delle capability: `artifact Namespace.Name [Http, Db, Clock] -> HttpOut { ... }` (ogni chiamata a un `Port` non dichiarato nell'header fallisce in compilazione con `CAPABILITY_DENIED`).
  - Trigger dichiarativo: `on http POST "/records"` oppure `on call(arg: T)`.
  - Nodi SSA immutabili e aciclici (`node_id = expr`), ordinati topologicamente; zero mutazioni e zero cicli (`DAG_CYCLE`).
  - **Guardie di dominio tipizzate**: `g = guard <pred> else <ErrVariant>` seguite da ramo `| <ErrVariant> -> <handler>`.
  - **Routing Totale degli Errori (Maranget)**: ogni operazione che dichiara `! Err1 | Err2` richiede la copertura esaustiva di tutte le varianti tramite bracci `| Pattern -> Expr` (che terminano l'`Artifact` restituendo il tipo di uscita oppure producono un valore di recupero dello stesso tipo `Ok`). Wildcard `_` sui rami di errore principali vietato salvo esplicita mappatura residuale.
  - Uscita finale unica: `emit <expr>`.

### 2.4 `Topology` (Wiring Dichiarativo Produzione vs Pure Test)

Collega staticamente i `Port` ai provider concreti (`JvmHttp`, `JdbcDb`, `NioFs`, `SysClock`, `RandomUuid`, `JvmSha256`) o agli handler puri deterministici in memoria (`MemHttp`, `MemDb`, `MemFs`, `FixedClock`, `SeqUuid`, `PureSha256`) senza file YAML/reflection DI.

---

## 3. Protocollo di Patch Atomico Node-Addressed (`NDJSON`)

Ogni riga è un'operazione JSON atomica applicata da `NodePatchEngine` sull'AST, seguita da type/effect check, ricalcolo degli hash Merkle `sha256` per nodo/artefatto e ri-emissione canonica (`rosettac patch` / `rosettac fmt`):

- `add_schema_field`, `update_schema_field`, `remove_schema_field`
- `add_node`, `replace_node`, `delete_node`
- `wire_error`, `set_guard`
- `update_topology`

---

## 4. Pipeline del Compilatore (`:compiler`) & Target JVM #1 (`:runtime-jvm`)

### 4.1 Pipeline Multi-Stadio (`dev.rosetta.compiler`)

1. **Frontend**: `RosettaLexer` $\rightarrow$ `RosettaParser` (LL(1) ricorsivo discendente a zero ambiguità, validato contro [`rosetta-v0.1.gbnf`](../../compiler/src/main/resources/grammar/rosetta-v0.1.gbnf)) $\rightarrow$ `CanonicalFormatter` + `NodePatchEngine` + `MerkleHasher`.
2. **`HIR`**: Desugaring di `pick`/`omit`/`extend`, annotazioni `@table`/`@pk`/`@unique`/`@pii`/`@sensitive`/`@secret`, risoluzione nomi e verifica aciclicità DAG + SSA.
3. **Static Soundness Gate (`check`)**:
   - `BidirectionalTypeChecker`: inferenza/verifica tipi, record chiusi, capability isolation (`CAPABILITY_DENIED`), URL sensitivity gate (`URL_SENSITIVE_FIELD` se `@pii`/`@sensitive`/`@secret` compaiono in path/query HTTP), linearità `@linear` (`LINEARITY_VIOLATION`).
   - `RefinementValidator`: verifica statica di intervalli/costanti sui predicati (`>0`, `>=1`, `1..100`, regex) con emissione di controesempio su violazione statica (`INVARIANT`) e sintesi automatica di guardie `RefineGuard` agli ingressi non fidati (`Http`).
   - `MarangetExhaustivenessChecker`: verifica matriciale di esaustività e non-ridondanza su tutte le unioni di errore e `match` su `enum`/`union` (`UNHANDLED_ERROR_VARIANT`).
4. **`MIR` $\rightarrow$ `LIR`**: Grafo SSA/ANF tipizzato con passaggi `DeadNodeElimPass` ed `EvidencePassingPass` (abbassamento dei `Port` a chiamate dirette su `EvidenceVector`, zero allocazioni di continuazioni), seguito da istruzioni `LIR` agnostiche dal target + esportazione di `META-INF/rosetta/dag-index.json` (grafo dipendenze e metadati di redazione per il runtime).
5. **Backend Bytecode JVM 21 LTS (`ClassfileBackend` + `AsmClassfileBackend`)**:
   - Emissione diretta di bytecode **Java 21 standard (`Opcodes.V21` = `65.0`, zero `--enable-preview`)** tramite `org.ow2.asm:asm:9.9` con `COMPUTE_FRAMES | COMPUTE_MAXS`, garantendo compatibilità `java -Xverify:all` sia su **JDK 21 LTS** sia su **JDK 25/26**.
   - **Post-Emit Capability Bytecode Verifier**: ispeziona constant pool e `MethodInsnNode` delle classi `Artifact` emesse, bloccando qualsiasi riferimento a `java/io/File`, `java/nio/file/Files`, `java/lang/Runtime`, `java/lang/ProcessBuilder`, `java/lang/reflect/*`, `java/sql/DriverManager` o `System.exit`.
   - `UberJarPackager`: assembla classi emesse, `dag-index.json`, `:runtime-jvm` e dipendenze runtime (fondendo correttamente `META-INF/services/java.sql.Driver` per H2 e PostgreSQL) in un singolo `.jar` eseguibile.
   - CLI `rosettac` (`RosettaCli`): comandi `check`, `fmt`, `patch`, `compile`, `run`, `replay`, `stub-maven`.

### 4.2 Micro-Kernel Runtime & Maven Bridge #1 (`dev.rosetta.runtime`)

1. **`LoomHttpServer`**: `com.sun.net.httpserver.HttpServer` + `Executors.newVirtualThreadPerTaskExecutor()`. **Zero blocchi `synchronized`** (usa `ReentrantLock` / strutture lock-free per azzerare il carrier thread pinning). Limite dimensione body (`64 KiB`), JSON parser rigoroso (`additionalProperties: false`, zero coercizione tipi implicita), endpoint `/health` nativo o da `Artifact`.
2. **`JdbcDbPort`**: `HikariDataSource` configurabile da `BENCH01_DB_URL` / `BENCH01_DB_USER` / `BENCH01_DB_PASSWORD`, migrazione SQL deterministica all'avvio, `PreparedStatement` parametrizzati al 100%, transazioni esplicite `READ_COMMITTED` con rollback garantito in `finally`, optimistic lock atomico (`UPDATE ... WHERE id = ? AND version = ?` + `SELECT` disambiguante `404` vs `409`), normalizzatore `SQLSTATE` H2/PostgreSQL (`23505` $\rightarrow$ `Unique`, `23514`/`23513` $\rightarrow$ `Check`/unmapped). Include `Slf4jSilentProvider` per sopprimere log verbosi di librerie terze.
3. **`NioFsPort`**: confinamento canonico del path dentro `BENCH01_EXPORT_DIR` (`normalize().startsWith(rootDir)` + controllo anti-symlink), scrittura UTF-8 su file `.tmp` nella stessa directory + `FileChannel.force(true)` + `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` + `Files.deleteIfExists(tmp)` incondizionato in `finally` (`mustLeaveZeroTmpFiles: true`).
4. **Pure In-Memory Ports (`MemDbPort`, `MemFsPort`, `MemHttpPort`, `FixedClockPort`, `SeqUuidPort`)**: implementazioni algebriche pure con fault-injection deterministica (`seed`) per testare gli `Artifact` in `< 1 s` senza container.

---

## 5. Architettura Causale degli Errori, Replay Capsules & Governance GDPR / EU AI Act

### 5.1 Unified AI Diagnostic Envelope (`40–100` Token Garantiti)

Formato JSON compatto a singola riga (8 chiavi fisse, verificato tra `60` e `96` token su tutti e 3 i tokenizer):

```json
{"stage":"PORT","code":"DB_CONSTRAINT","origin":"Record.Create#ins","cause":{"port":"Db","sql":"23514","ck":"ck_flt1_forbidden_title"},"slice":{"req.amount":20.0,"req.code":"FLT1B-1"},"expect":["schema_ok","violated:CHECK"],"cap":"cap:7a91c0","fix":["wire_error","ins","Check"]}
```

- **`stage`**: `PARSE | TYPE | EFFECT | SMT | PORT | FFI | TEST`
- **`code`**: `VALIDATION | INVARIANT | CONTRACT | DB_CONSTRAINT | DB_CONNECTIVITY | FS_IO | EXT_FFI | CONCURRENCY | NOT_FOUND | CAPABILITY_DENIED | LINEARITY_VIOLATION | DAG_CYCLE | UNHANDLED_ERROR_VARIANT | URL_SENSITIVE_FIELD | BUG_INTERNAL`
- **`BackwardDataflowSlicer`**: attraversa all'indietro `dag-index.json` a partire da `origin` lungo gli archi dati/guardia effettivamente eseguiti nel `ExecutionTraceBuffer` dell'invocazione corrente, estraendo il sottografo minimo `slice`.

### 5.2 Deterministic Replay Capsules (`< 5 ms`)

Su ogni errore `PORT` / `FFI` / `BUG_INTERNAL` non mappato o tracciato, `ReplayCapsuleRecorder` produce una capsula deterministica (`capsule_version: "0.1"`, `capsule_id`, `artifact`, `artifact_hash`, `seed`, `ingress`, `port_log[]`, `origin_node`, `expected_diagnostic`). `ReplayRunner` riesegue il bytecode compilato dell'`Artifact` in memoria contro `RecordedPortHandler` in **`< 5 ms`** senza avviare HTTP server, DB o filesystem.

### 5.3 Safeguard Obbligatori GDPR (Art. 25, Art. 9) & EU AI Act (Reg. UE 2024/1689)

1. **Dual-Channel Error Hygiene**:
   - *Canale A (Client HTTP — `ApiErrorResponse`)*: messaggi statici sanitizzati, `mustNotLeakStackTrace: true`, zero nomi di classi Java, zero SQL, zero constraint DB interni (`ck_*`), zero path OS.
   - *Canale B (Sink Diagnostico IA — `UnifiedDiagnosticEnvelope`)*: emesso su canale diagnostico strutturato (`server.log` / sink JSON) in singola riga compatta.
2. **Data Scrubbing & Pseudonimizzazione by Construction**:
   - Campi `@secret` $\rightarrow$ `"[REDACTED]"` ovunque (`slice`, log, `ReplayCapsule`).
   - Campi `@pii` / `@sensitive` $\rightarrow$ token HMAC con metadati di forma (`"hmac:<8hex>|len:<n>"`) in `slice`/log e **pseudonimizzazione deterministica format-preserving** nelle `ReplayCapsule` su disco (preservando lunghezza/regex/range per la riesecuzione `< 5 ms` senza mai salvare dati personali/sanitari in chiaro).
3. **EU AI Act Art. 12, 13, 14, 15**:
   - *Art. 15 (Robustezza & Anti-Allucinazione)*: grammatica GBNF deterministica + Total Error Algebra + runtime 100% deterministico privo di dipendenze LLM a runtime.
   - *Art. 12 & 13 (Tracciabilità & Spiegabilità)*: hash Merkle `sha256` per nodo/artefatto, `slice` causale deterministica e `ReplayCapsule`.
   - *Art. 14 (Sorveglianza Umana)*: contratti esterni immutabili (`OpenAPI`, `schema.sql`, `failure-matrix.json`) presidiati dall'umano ai morsetti.
