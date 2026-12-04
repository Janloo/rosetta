# Rosetta v0.1 — Canonical Language, IR & Causal Runtime Specification

> [!WARNING]
> **SUPERSEDED (Historical M2 Archive)**: This document describes early `v0.1` syntax and has been superseded by **Rosetta v0.3**.
> For current authoritative syntax, built-in ports, and agent guidelines, use:
> - Primer & Skill: [`skills/rosetta/SKILL.md`](../../skills/rosetta/SKILL.md)
> - Grammar (GBNF): [`rosetta-v0.3.gbnf`](../src/main/resources/grammar/rosetta-v0.3.gbnf)
> - Live built-in port catalog: `java -jar compiler/build/libs/rosetta-compiler.jar ports --json`

> **Status**: `Historical Archive (Frozen for Milestone M2)` (`2026-11-25`)
> **Grammar**: [`rosetta-v0.1.gbnf`](rosetta-v0.1.gbnf)
> **Diagnostic Schema**: [`rosetta-diagnostic-envelope.schema.json`](rosetta-diagnostic-envelope.schema.json)

---

## 1. Design Principles & Single-Token Vocabulary

Rosetta v0.1 eliminates human-centric imperative statements, multi-file layering (`Controller/Service/Repository/Entity/DTO/Mapper`), `null`, and exception stack unwinding. Every core keyword is a **single lowercase English/math token** across BPE (`o200k_base`, `cl100k_base`) and SentencePiece (`gemma_sentencepiece`):

`schema`, `port`, `artifact`, `topology`, `patch`, `invariant`, `verify`, `bind`, `profile`, `ext`, `in`, `out`, `err`, `ok`, `tx`, `sql`, `http`, `fs`, `clock`, `uuid`, `match`

---

## 2. The 4 Orthogonal Constructs (`DEC-03`)

### 2.1 `schema` — Domain Algebra & Refinements
Defines a closed product record with inline refinement predicates and cross-field invariants:

```text
schema Record {
  id: Uuid
  code: Str[1..32, "^[A-Za-z0-9._-]+$"]
  title: Str[1..120]
  amount: Dec{>0}
  status: Enum[DRAFT | ACTIVE | ARCHIVED] = "DRAFT"
  version: Int{>=1} = 1
  createdAt: Ts
  updatedAt: Ts
  invariant positive_amount : amount > 0
}
```

- **Structural Projection**: `Record{code, title, amount}` projects a subset of fields without defining separate Request/Response DTOs.

### 2.2 `port` — Typed Capabilities & Polyglot Bridge (`DEC-06`)
Declares typed external capability boundaries and closed error unions (`! Err1 | Err2`):

```text
port Db ext("Maven", "com.h2database:h2:2.5.252") {
  insert(table: Str, row: Record) -> Record ! Unique | DbConstraint | DbIo
  getById(table: Str, id: Uuid) -> Record ! NotFound | DbIo
  queryPage(table: Str, status: Opt<Str>, page: Int{>=0}, size: Int[1..100]) -> RecordPage ! DbIo
  updateLock(table: Str, id: Uuid, expectedVersion: Int{>=1}, patch: Record{title, amount, status}) -> Record ! NotFound | Conflict | DbIo
  deleteById(table: Str, id: Uuid) -> Bool ! NotFound | DbIo
}
```

### 2.3 `artifact` — Immutable SSA Dataflow + Effect DAG (`DEC-04`, `DEC-05`)
Models a business capability as a Directed Acyclic Graph of `node_id`-addressed operations (`n1`, `n2`, ...) with explicit effect capabilities (`[HttpIn, Db, Clock, Uuid]`) and **Total Error Algebra** routing (`| Err.<Variant> -> out:<status>`):

```text
artifact Record.Create [HttpIn, Db, Clock, Uuid] -> HttpOut {
  n1 = HttpIn.body(POST, "/records", Record{code, title, amount})
       | Err.BadJson -> out:400("BAD_REQUEST")
       | Err.Validation -> out:422("VALIDATION_ERROR")
  n2 = Uuid.next()
  n3 = Clock.now()
  n4 = Db.insert("records", {id: n2.ok, code: n1.ok.code, title: n1.ok.title, amount: n1.ok.amount, status: "DRAFT", version: 1, createdAt: n3.ok, updatedAt: n3.ok})
       | Err.Unique("uq_records_code") -> out:409("DUPLICATE_CODE")
       | Err.DbConstraint -> out:500("INTERNAL_ERROR")
       | Err.DbIo -> out:500("INTERNAL_ERROR")
  n5 = HttpOut.json(201, n4.ok)
  verify status_is_draft : n4.ok.status == "DRAFT"
}
```

- **Canonical Normal Form**: Nodes are topologically sorted by dependency depth (`depth(n) = 0` for root ingress/effect nodes, `1 + max(depth(inputs))` for dependent nodes, tie-broken lexicographically) and assigned deterministic SHA-256 content hashes (`h:<12hex>`).
- **Compile-Time Totality**: Every error variant declared by a port operation MUST be wired via `| Err.<Variant> -> ...`. Unwired error variants fail compilation with `stage: "EFFECT"`, `code: "E_UNHANDLED_ERROR_VARIANT"`.

### 2.4 `topology` — Declarative System Wiring
Binds abstract ports either to production JVM/Maven Target #1 providers or to pure deterministic in-memory handlers:

```text
topology Bench01Prod profile prod {
  bind HttpIn -> JvmVirtualThreadHttp(port: 8080)
  bind Db -> JdbcPool(url: "env:BENCH01_DB_URL")
  bind Fs -> NioAtomicFs(dir: "env:BENCH01_EXPORT_DIR")
  bind Clock -> SystemUtcClock()
  bind Uuid -> Rfc4122Uuid()
}

topology Bench01Test profile test {
  bind HttpIn -> InMemoryHttp()
  bind Db -> InMemoryRelationalDb()
  bind Fs -> InMemoryAtomicFs()
  bind Clock -> VirtualMonotonicClock(seed: 42)
  bind Uuid -> DeterministicUuid(seed: 42)
}
```

---

## 3. Node-Addressed Atomic Patch Protocol

Incremental AI edits operate on `node_id`s instead of line diffs:

```text
patch Record.Create {
  replace_node(n3, n3 = Clock.now())
  wire_error(n4, Err.Unique, out:409("DUPLICATE_CODE"))
  add_node(n6 = HttpOut.header("Location", "/records"))
  delete_node(n6)
}
```

---

## 4. Unified AI Diagnostic Envelope & Replay Capsules (`< 5 ms`)

Every compile-time (`PARSE`, `TYPE`, `EFFECT`, `EXHAUSTIVENESS`, `LINEARITY`, `SMT`) and runtime (`TEST`, `RUNTIME_PORT`, `FFI`) error emits the single-line JSON schema in [`rosetta-diagnostic-envelope.schema.json`](rosetta-diagnostic-envelope.schema.json) (~40–100 tokens, zero stack trace).
