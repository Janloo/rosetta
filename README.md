<p align="center">
  <img src="docs/assets/rosetta-icon.jpg" alt="Rosetta — AI-Native Programming Language" width="160" />
</p>

<h1 align="center">Rosetta</h1>

**Rosetta** è un linguaggio di programmazione sperimentale **AI-native, trasversale e non human-friendly**, progettato per minimizzare congiuntamente:

1. il consumo totale di token (scrittura, lettura contesto, manutenzione),
2. il numero di iterazioni necessarie all'IA per convergere alla soluzione corretta (`pass@1`, $R_{\text{mnt}} \le 1$ e diagnosi/riparazione errori $R_{\text{fault}} \le 1$),
3. il costo e i tempi di verifica formale ed end-to-end.

L'essere umano non scrive né legge il codice interno: interagisce esclusivamente **"ai morsetti"** (specifiche e contratti in ingresso, suite di test black-box su API/DB/File e certificati di correttezza in uscita).

---

## Pilastri Architetturali

- **Modello a 4 Costrutti Ortogonali (`Schema`, `Port`, `Artifact`, `Topology`)**: sostituisce il flusso imperativo sequenziale e la frammentazione OOP multi-file con grafi dataflow/effetti di alto livello indirizzati per `node_id`.
- **Architettura Causale degli Errori**: algebra totale degli errori (zero `null`, zero eccezioni non tracciate), `origin_node` esatto, *Backward Dataflow Slicing* automatico sul grafo immutabile, *Deterministic Replay Capsules* (`< 5 ms` in memoria) e diagnostica JSON compatta unificata.
- **Trasversalità Multi-Target & Polyglot Dependency Bridges**: semantica agnostica dal runtime con **Target #1 JVM 21/25 LTS**, **Target #2 WASM/WIT + JS/ESM** (identità Merkle `dag-index.json` cross-target) e **4 Polyglot Bridges** (`maven`, `npm`, `pypi`, `wasm:wit`) dietro `Port` tipizzati e sanitizzati.
- **Verifica Black-Box ("Human at the Terminals")**: stessa suite di test esterni eseguibile sia contro Rosetta sia contro baseline tradizionali (Java/Spring Boot, TypeScript/Node, Python) su applicazioni 3-tier di Livello 1 (`Bench-01`, 7 endpoint) e Livello 2 (`RealWorld Conduit`, 21 endpoint).

---

## Componenti & Stato Attuale (`M8 Completata — Rosetta v0.3 "Enterprise-Ready"`)

- **Primer / Skill ufficiale per Agenti IA**: [`skills/rosetta/SKILL.md`](skills/rosetta/SKILL.md) + esempio verificato in CI [`skills/rosetta/examples/inventory.ros`](skills/rosetta/examples/inventory.ros) · catalogo porte live via `rosettac ports --json` · grammatica [`rosetta-v0.3.gbnf`](compiler/src/main/resources/grammar/rosetta-v0.3.gbnf) · licenza [`LICENSE`](LICENSE) (Apache-2.0).
- **Validazione Esterna `exp2-prenotazioni` (`M8`, 9 endpoint + fallback, 46 casi black-box)**: [`examples/coworking-rosetta-v03/`](examples/coworking-rosetta-v03/) (`6.1 KB`, `26` obblighi SMT `UNSAT`, **`46/46` PASS** su suite esterna indipendente con `-Xverify:all` e `4/4` test di concorrenza) + runner cieco locale Ollama [`tools/ollama-bench/`](tools/ollama-bench/).

- **Compilatore, Verifica Formale SMT & CLI `rosettac` (`M2`–`M6`)**: [`compiler/`](compiler/) — parser LL(1) / grammatica GBNF `v0.1` e `v0.2` ([`rosetta-v0.1.gbnf`](compiler/src/main/resources/grammar/rosetta-v0.1.gbnf), [`rosetta-v0.2.gbnf`](compiler/src/main/resources/grammar/rosetta-v0.2.gbnf) con clausole tipizzate riusabili `policy`, `use policy`, `| @Policy(...)` e `serve *`), `NodePatchEngine` NDJSON (`15` op atomiche incluse `upsert_policy`, `use_policy`, `add_oracle`), `MerkleHasher` retrocompatibile al bit, `PolicyExpander` con proiezione deterministica $\Pi_{\Delta(n)}$, pipeline `HIR -> MIR -> LIR`, gate statici + Maranget + privacy GDPR `SENSITIVE_ERROR_LEAK`, **Motore Formale SMT a Compile-Time** (`SmtVerificationEngine` + `DeterministicSmtSolver` + `SmtLib2Emitter`, comando `rosettac smt`, controesempi `< 100` token), **4 Polyglot Bridges** (`Maven`, `npm` `.d.ts`, `PyPI` `.pyi`, `WASM WIT`), **Target #1 JVM 21 (`v65.0`)** e **Target #2 Eseguibile `WasmWitBackend`** (`realworld-rosetta.wasm` + `adapter.mjs` capability-confined) — **`54/54` test JUnit 5 PASS**, JaCoCo **`87.20%` linee**.
- **Micro-Kernel Runtime JVM & Host Runtime WASM (`M2`–`M6`)**: [`runtime-jvm/`](runtime-jvm/) e [`wasm-host-runner.mjs`](benchmarks/bench-01-terminals/suite-m5/wasm-host-runner.mjs) — `LoomHttpServer` Virtual Threads (zero `synchronized`), `JdbcDbPort` relazionale (H2/PostgreSQL) + host runner WASM su `node:sqlite`, `JwtAuthPort`/`PureAuthPort` (HMAC-SHA256 + PBKDF2), `NioFsPort` atomico confinato, `Codec` (JSON + CSV + Markdown), `Hash` (SHA-256), `PrivacyScrubber` GDPR, `BackwardDataflowSlicer`, `UnifiedDiagnosticEnvelope` e `ReplayRunner` (`< 2 ms`) — **`23/23` test JUnit 5 PASS** in `:runtime-jvm` (JaCoCo **`82.50%` linee**) e **`13/13` casi black-box PASS** sia su JVM sia su WASM/WIT.
- **Benchmark Livello 1 — `Bench-01` (`M1`, `M3`, `M4`, 7 endpoint)**:
  - Rosetta: [`examples/bench-01-rosetta/`](examples/bench-01-rosetta/) (`v0.1`, `-82.3%` token) e [`examples/bench-01-rosetta-m4/`](examples/bench-01-rosetta-m4/) (`v0.2`, `-82.0%` token app, `-80.8%` manutenzione, `-89.4%` fault repair).
  - Baseline #1 Java/Spring Boot 4.2: [`benchmarks/baseline-java-spring/`](benchmarks/baseline-java-spring/) e [`benchmarks/baseline-java-spring-m4/`](benchmarks/baseline-java-spring-m4/).
- **Benchmark Livello 2 — `RealWorld Conduit + File Export` (`M5`–`M6`, 21 endpoint)**:
  - Rosetta `v0.1` / `M5`: [`examples/realworld-rosetta/`](examples/realworld-rosetta/) e [`examples/realworld-rosetta-m5/`](examples/realworld-rosetta-m5/) (`-67.8%` token app).
  - Rosetta `v0.2` / `M6` (con `policy` compaction + invarianti SMT + parità WASM/JVM): [`examples/realworld-rosetta-m6/`](examples/realworld-rosetta-m6/) (**`-39.91%`** token su `realworld.ros` rispetto a M5, **`-79.60%`** token app vs Java/Spring, elasticità $\alpha_{\text{repo}} = \mathbf{0.759} < 0.85$, `68` obblighi SMT dimostrati `UNSAT`, boot **`159 ms` WASM / `752 ms` JVM** vs `5,670 ms` Spring Boot).
  - Baseline #1 Java/Spring Boot 4.2: [`benchmarks/baseline-java-spring-realworld/`](benchmarks/baseline-java-spring-realworld/) (`v0.1`) e [`benchmarks/baseline-java-spring-realworld-m5/`](benchmarks/baseline-java-spring-realworld-m5/) (`v0.2`).
- **Morsetti Black-Box & Audit Multi-Tokenizer**: [`benchmarks/bench-01-terminals/`](benchmarks/bench-01-terminals/) — suite black-box M1/M4/M5 (`suite/`, `suite-m4/`, `suite-m5/`), OpenAPI 3.1 Zero-`any` (`spec/`), fault harness (`faults/`) e contatori reali `o200k_base` / `cl100k_base` / `gemma_sentencepiece` (`metrics/`).
- **Benchmark Out-of-Sample — `Bench-02: ExpenseFlow` (`M7`, 12 endpoint, Zero-Touch Compiler Freeze)**:
  - Confronto a 3 linguaggi / 4 runtime (`java-spring`, `python-fastapi`, `rosetta-jvm`, `rosetta-wasm`) con parità black-box **`100%` (`11/11` casi)** in `v1` e `v2`: [`examples/expenseflow-rosetta/`](examples/expenseflow-rosetta/), [`examples/expenseflow-rosetta-v2/`](examples/expenseflow-rosetta-v2/), [`benchmarks/baseline-java-spring-expenseflow/`](benchmarks/baseline-java-spring-expenseflow/), [`benchmarks/baseline-python-fastapi-expenseflow/`](benchmarks/baseline-python-fastapi-expenseflow/), [`benchmarks/bench-02-expenseflow/`](benchmarks/bench-02-expenseflow/).
  - Risultati `v2` (`o200k_base`): **`-76.84%`** codice applicativo vs Java / **`-54.97%`** vs Python (**`-83.54%` / `-73.05%`** repo totale), **`-83.59%` / `-80.57%`** manutenzione `CR-1 + CR-2` (`R_mnt = 1` `pass@1`), **`-79.78%` / `-86.32%`** fault repair `FLT-1` (`ReplayCapsule` **`0.369 ms`** / **`0.224 ms`**, zero leak PII/IBAN), **`80`** obblighi SMT `UNSAT`, `TestPure` **`2.046 ms`**, boot WASM **`110 ms`** (`.wasm` **`11.47 KB`**).
- **Stato operativo e KPI**: [`PROJECT-STATE.md`](PROJECT-STATE.md)
- **Documentazione & Report Empirici**: [`01-analisi-rosetta-v0.1.md`](docs/analisi/01-analisi-rosetta-v0.1.md) · [`02-specifica-m2-rosetta-v0.1.md`](docs/analisi/02-specifica-m2-rosetta-v0.1.md) · [`03-report-empirico-m4-rosetta-v0.1.md`](docs/analisi/03-report-empirico-m4-rosetta-v0.1.md) · [`04-report-empirico-m5-rosetta-v0.1.md`](docs/analisi/04-report-empirico-m5-rosetta-v0.1.md) · [`05-report-empirico-m6-rosetta-v0.2.md`](docs/analisi/05-report-empirico-m6-rosetta-v0.2.md) · [`06-piano-bench02-expenseflow-polyglot-m7.md`](docs/analisi/06-piano-bench02-expenseflow-polyglot-m7.md) · [`07-report-empirico-m7-java-python-rosetta.md`](docs/analisi/07-report-empirico-m7-java-python-rosetta.md)
- **Direttive locali per agenti IA**: [`AGENTS.md`](AGENTS.md)
