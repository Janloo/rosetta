# Specifica Linguaggio Canonico — Rosetta v0.1 (`M2`)

> **Stato**: `Congelato per Milestone M2` (`2026-11-25`)  
> **Grammatica Constrained Decoding**: [`compiler/grammar/rosetta-v0.1.gbnf`](../../compiler/grammar/rosetta-v0.1.gbnf)  
> **Schema Diagnostica Causale**: [`compiler/grammar/rosetta-diagnostic-envelope.schema.json`](../../compiler/grammar/rosetta-diagnostic-envelope.schema.json)

---

## 1. Principi Sintattici & Densità Token (`Zero Code-Golf Trap`)

1. **Keyword a Singolo Token BPE/SentencePiece**:
   Tutte le keyword riservate di Rosetta v0.1 (`schema`, `port`, `artifact`, `topology`, `invariant`, `verify`, `bind`, `profile`, `prod`, `test`, `ext`, `patch`, `add_node`, `replace_node`, `wire_error`, `delete_node`, `true`, `false`) sono parole inglesi minuscole che mappano a **1 singolo token** (o 2 per gli identificatori di patch compositi) su `o200k_base`, `cl100k_base` e `gemma_sentencepiece`, azzerando la frammentazione da sigilli ASCII.
2. **Grammatica LL(1) Senza Ambiguità**:
   - Nessuna tabella di precedenza operatori implicita.
   - Nessuno zucchero sintattico opzionale: un intento semantico ha **una e una sola forma canonica**.
3. **Content Addressing Deterministico (`h:<12hex>`)**:
   Ogni nodo (`n1`, `n2`, ...) e ogni costrutto (`schema`, `port`, `artifact`, `topology`) riceve un digest SHA-256 troncato a 12 cifre esadecimali (`h:9f3a12c04b1e`) calcolato sulla forma canonica normalizzata.

---

## 2. I 4 Costrutti Ortogonali

### 2.1 `schema` — Algebra dei Tipi, Proiezioni Strutturali & Refinements

Un singolo `schema` sostituisce `Entity`, `CreateRequestDTO`, `UpdateRequestDTO`, `ResponseDTO` e `Mapper`:

```text
schema Record {
  id: Uuid
  code: Str[1..32, "^[A-Za-z0-9._-]+$"]
  title: Str[1..120, ".*\\S.*"]
  amount: Dec{>0}
  status: Enum[DRAFT | ACTIVE | ARCHIVED] = DRAFT
  version: Int{>=1} = 1
  createdAt: Ts
  updatedAt: Ts
}
```

- **Proiezione Strutturale**: `Record{code, title, amount}` seleziona un sottoinsieme tipizzato dei campi con le relative regole di validazione/refinement senza ridefinire nuove classi.

### 2.2 `port` — Capabilities Tipizzate & Polyglot Bridge #1 (`Maven`)

Ogni interazione con I/O, database, filesystem, clock o librerie esterne passa da un `port` con **Total Error Algebra** (`-> OkType ! Err1 | Err2`):

```text
port Db {
  insert(table: Str, row: Record) -> Record ! Unique | DbConstraint | DbIo
  getById(table: Str, id: Uuid) -> Record ! NotFound | DbIo
  queryPage(table: Str, status: Opt<Str>, page: Int{>=0}, size: Int[1..100]) -> RecordPage ! DbIo
  updateLock(table: Str, id: Uuid, expectedVersion: Int{>=1}, patch: Record{title, amount, status}) -> Record ! NotFound | Conflict | DbIo
  deleteById(table: Str, id: Uuid) -> Bool ! NotFound | DbIo
}

port Fs {
  writeAtomicJson(fileName: Str, payload: Record) -> FsReceipt ! FsIo
}

port Codec ext("Maven", "org.ow2.asm:asm:9.11.1") {
  inspectClass(bytes: Str) -> Str ! ExtFfi
}
```

### 2.3 `artifact` — Dataflow + Effect DAG SSA Immutabile

Un `artifact` rappresenta una funzionalità applicativa completa (es. `Record.Create`, `Record.Export`) come grafo aciclico diretto di nodi SSA (`n1`, `n2`, ...):

```text
artifact Record.Create [HttpIn, Db, Clock, Uuid] -> HttpOut {
  n1 = HttpIn.body(POST, "/records", Record{code, title, amount})
       | Err.BadJson -> out:400("BAD_REQUEST", "CONTRACT")
       | Err.Schema -> out:422("VALIDATION_ERROR", "VALIDATION")
  n2 = Uuid.next()
  n3 = Clock.now()
  n4 = Db.insert("records", {id: n2, ...n1, status: "DRAFT", version: 1, createdAt: n3, updatedAt: n3})
       | Err.Unique("uq_records_code") -> out:409("DUPLICATE_CODE", "DB_CONSTRAINT")
       | Err.DbConstraint -> out:500("INTERNAL_ERROR", "INTERNAL")
       | Err.DbIo -> out:500("INTERNAL_ERROR", "INTERNAL")
  n5 = HttpOut.json(201, n4)
}
```

Regole statiche verificate dal compilatore:
1. **Acyclic Dataflow & Dominanza**: ogni riferimento a `n_k` deve puntare a un nodo antecedente nell'ordinamento topologico.
2. **Effect-Row Soundness**: ogni `Port` invocato in `n_i` deve comparire nella lista `[HttpIn, Db, ...]` dell'intestazione `artifact`.
3. **Total Error Routing (Maranget Exhaustiveness)**: ogni variante d'errore dichiarata dall'operazione di `Port` deve essere collegata tramite `| Err.<Variant> -> ...`, senza rami mancanti né rami duplicati/irraggiungibili.
4. **Resource Linearity**: eventuali token lineari (`Tx.begin()`) devono essere consumati esattamente una volta.

### 2.4 `topology` — Wiring Statico Produzione vs Test In-Memory

```text
topology Bench01Prod profile prod {
  bind HttpIn -> JvmLoomHttp(port: 8080)
  bind Db -> MavenJdbc(url: "env:BENCH01_DB_URL")
  bind Fs -> JvmNioAtomicFs(dir: "env:BENCH01_EXPORT_DIR")
  bind Clock -> JvmUtcClock()
  bind Uuid -> JvmRandomUuid()
}

topology Bench01Sim profile test {
  bind HttpIn -> PureHttpSim()
  bind Db -> PureMemDb()
  bind Fs -> PureMemFs()
  bind Clock -> VirtualClock(seed: 42)
  bind Uuid -> VirtualUuid(seed: 42)
}
```

---

## 3. Protocollo di Patch Atomico Node-Addressed

Le modifiche evolutive o le riparazioni dell'IA operano per indirizzo di nodo senza riscrivere l'intero file:

- `add_node(n3_guard = Guard.require(n2.status != "ARCHIVED") | Err.Invariant -> out:409("ARCHIVED_RECORD_IMMUTABLE", "INVARIANT"))`
- `replace_node(n4, n4 = Db.insert(...))`
- `wire_error(n4, Err.Unique, out:409("DUPLICATE_CODE", "DB_CONSTRAINT"))`
- `delete_node(n3_guard)`

---

## 4. Pipeline `HIR -> MIR -> LIR -> JVM 21 Bytecode` & Diagnostica Causale

1. **`HIR`**: AST normalizzato con hash SHA-256 per nodo e proiezioni `Schema` espanse.
2. **`MIR`**: Grafo SSA tipizzato con archi espliciti di dato (`dataInputs`) ed effetto (`effectInput`) per il **Backward Dataflow Slicing** in $O(|V| + |E|)$.
3. **`LIR`**: Piano lineare di istruzioni target-agnostic con tabella delle adiacenze causali.
4. **`JVM 21 Bytecode Emitter`**: Emissione diretta tramite ASM `9.11.1` (`Opcodes.V21`, major version `65`, `COMPUTE_FRAMES`) di classi che implementano `dev.rosetta.runtime.core.RosettaArtifact`, verificabili con `java -Xverify:all` e `javap -v -p`.
5. **Deterministic Replay Capsules (`< 5 ms`)**: Registrazione automatica degli ingressi ed esiti dei `Port` (`cap:<12hex>`) e riesecuzione deterministica in memoria tramite `ReplayEngine` in `< 1 ms`.
