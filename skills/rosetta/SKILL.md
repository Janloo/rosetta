---
name: rosetta
description: Primer for writing, compiling and running a REST + relational-DB backend in the Rosetta language (.ros files, rosettac CLI, target jvm:21 / wasm:wit) without exploring the Rosetta repository. Use when writing or modifying .ros code or when asked to "develop in Rosetta".
---

# Rosetta Primer (Compiler v0.3)

Rosetta = one `.ros` file per module: `schema` (types + tables), `policy` (reusable error->HTTP maps), `artifact` (one endpoint = one dataflow DAG of nodes), `topology` (bindings).
Built-in ports (`Http, Db, Auth, Clock, Id, Fs, Hash, Codec, Str`) are **pre-declared**: do not declare them.
Read [`examples/inventory.ros`](examples/inventory.ros) first and adapt it.

> Authoritative references:
> - Grammar: `compiler/src/main/resources/grammar/rosetta-v0.3.gbnf`
> - Live built-in port catalog: `java -jar rosetta-compiler.jar ports --json`

---

## 1. Toolchain

Compiler fat-JAR: `<rosetta-src>/compiler/build/libs/rosetta-compiler.jar` (build with `./gradlew :compiler:rosettaCliJar`, JDK 21).

```bash
java -jar rosetta-compiler.jar check app.ros                              # {"status":"OK",...} or one-line JSON diagnostics (exit 1)
java -jar rosetta-compiler.jar fmt app.ros [--write]                      # canonical formatter
java -jar rosetta-compiler.jar smt app.ros [out.smt2]                     # compile-time SMT verification
java -jar rosetta-compiler.jar ports --json                               # live built-in port catalog (single source of truth)
java -jar rosetta-compiler.jar compile --target jvm:21 app.ros out/app.jar
SERVER_PORT=18901 java -jar out/app.jar
```

- You may also pass a directory containing `rosetta.toml` (with `entry = "src/app.ros"`) or `rosetta.toml` itself.
- No `schema.sql` is needed: DDL is synthesized from `@table` schemas at startup (`CREATE TABLE IF NOT EXISTS`) with **all SQL identifiers double-quoted** (reserved words like `day`, `key`, `value`, `user` work out of the box).

### Runtime Environment Variables

| Variable | Meaning |
|---|---|
| `SERVER_PORT` | HTTP port (default `8080`) |
| `SERVER_ADDRESS` | Bind host (default `0.0.0.0`; set `127.0.0.1` for loopback-only) |
| `ROSETTA_DB_URL` | JDBC URL (fallback alias: `BENCH01_DB_URL`). Default: fresh in-memory H2 in PostgreSQL mode |
| `ROSETTA_DB_USER` / `ROSETTA_DB_PASSWORD` | DB credentials (default user `sa`, empty password) |
| `ROSETTA_JWT_SECRET` | Secret for `Auth` port (random if unset) |
| `ROSETTA_EXPORT_DIR` | Root directory for atomic `Fs` writes (fallback alias: `BENCH01_EXPORT_DIR`) |

---

## 2. Syntax & Types

- Comments: `//`. Section order: `module x`, `schema`, `policy`, `artifact`, `topology`.
- One node per line. Indentation: 2 spaces in blocks, 4 spaces for error arms (`    | ...`).
- Primitive types: `str(1..80, ~"^re$")`, `str(>=3)`, `str(<=16)`, `int(>=0)`, `int(1..500)`, `dec(>0)`, `bool`, `uuid`, `time` (ISO-8601 UTC instant), `date` (real Gregorian `YYYY-MM-DD`, leap years checked), `bytes`, `unit`.
- Compound types: `opt[T]`, `list[T]`, `page[T]`, `map[K, V]`, `enum[A, B]`, `{a: int, b: str}`, `pick[S, f1, f2]`, `omit[S, f]`, `extend[S, {f: T}]`.
- String lengths are counted in **Unicode code points**. JSON integer literals are strictly validated (`5.0`/`1e2` -> `INVALID_TYPE`; integers beyond range -> `OUT_OF_RANGE`).
- Regex escapes (`\.`, `\d`, `\S`, `\w`, `\-`, etc.) are accepted uniformly in `~"..."`.

### Schema Annotations

| Annotation | Effect |
|---|---|
| `@table("name")` | Generates SQL table DDL; camelCase fields map to `snake_case` columns |
| `@open` | On request/query schemas: **ignores unknown JSON properties** (*tolerant reader*) and collects all query format/range errors into `Invalid(errors)` |
| `@pk` | Primary key column |
| `@unique("uq_name")` | Unique constraint (surfaces as `Unique(constraint)`) |
| `@internal` | Persisted in DB and readable inside `.ros` (e.g. `cur.version`), **automatically omitted from JSON HTTP responses** |
| `@pii`, `@pseudo`, `@sensitive`, `@secret` | GDPR taint tracking; reaching logs/URLs is a compile error (`SENSITIVE_ERROR_LEAK`) |

---

## 3. Artifacts, Routing & Built-in Ports

Run `java -jar rosetta-compiler.jar ports --json` for the exact signature and required error variants of every port op. Key highlights:

- **HTTP Ingress & Binding**:
  - `Http.bind[T]("path.<name>")` -> `BadRequest` on invalid UUID/int, `Invalid(errors)` on refinement violation.
  - `Http.parseBody()` -> syntax-only JSON object check (`BadRequest`). Call **before** `Db.get` and `Http.bind[Req]("body")` when your contract requires `400 MALFORMED_JSON -> 404 NOT_FOUND -> 422 VALIDATION_FAILED` ordering.
  - `Http.bind[Req]("body")` / `Http.bind[Query]("query")` -> validates all fields and returns `Invalid(errors)` where each `FieldViolation` has `{field, code, message}` with standard machine codes: `REQUIRED`, `INVALID_TYPE`, `TOO_SHORT`, `TOO_LONG`, `OUT_OF_RANGE`, `INVALID_FORMAT`, `UNKNOWN_FIELD`.
  - `Http.reply(status, body)` / `Http.reply(status, body, {Location: "..."})` / `Http.empty(204)` / `Http.fail(status, code, category, msg, errors)`.
- **Declarative 404 Fallback**:
  ```rosetta
  artifact Http.Fallback [Http] -> HttpOut {
    on http fallback
    emit Http.fail(404, "NOT_FOUND", "NOT_FOUND", "Endpoint not found", [])
  }
  ```
- **Relational DB (`Db`)**:
  - `Db.txBegin()`, `Db.txCommit(tx)` (linear `@linear` handle — every `tx` must be committed or fail cleanly).
  - `Db.insert[T]([tx,] table, row)`, `Db.upsert[T]([tx,] table, conflictCol, row)`, `Db.get[T]([tx,] table, id)`, `Db.getBy[T]([tx,] table, field, val)`.
  - `Db.queryPage[T](table, filter, orderBy, page, size)`, `Db.queryList[T]([tx,] table, filter, orderBy)`.
  - `Db.updateOptimistic[T]([tx,] table, id, expectedVer, patch)`, `Db.updateBy[T]([tx,] table, id, patch)`.
  - `Db.deleteById([tx,] table, id)`, `Db.deleteBy([tx,] table, filter)`.
  - `Db.exists([tx,] table, filter)`, `Db.count([tx,] table, filter)`, `Db.sumInt([tx,] table, col, filter)`, `Db.sumDec([tx,] table, col, filter)`.
  - **Optional filters**: any `opt[T]` field with value `None` in a `filter` record is skipped automatically in `WHERE` (no duplicate queries needed!).
  - `orderBy` uses `snake_case` SQL column names (e.g. `"day ASC, member_email ASC, id ASC"`).

---

## 4. Policies, Guards & Concurrency Pattern

```rosetta
policy Std {
  | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", "CONTRACT", msg, [])
  | Invalid(errors) -> Http.fail(422, "VALIDATION_FAILED", "VALIDATION", "Validation failed", errors)
  | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Database error", [])
}
```
- `use policy P1, P2(...)` applies to all fallible nodes in the artifact; explicit per-node arms override the policy.
- Do **not** put `use policy` on an artifact with zero fallible nodes (e.g. `/health`).
- Pure nodes cannot carry error arms.
- **SMT compile-time verification**: table column refinements (`int(>=0)`, `str(1..80)`) are proven statically on every `insert`/`update`. Always compute the next value and `guard` it before writing.
- **Concurrency invariant pattern**:
  1. `tx = Db.txBegin()`
  2. Read row (`Db.get` / `Db.upsert` on a counter row, or `Db.sumInt`) inside `tx`.
  3. `guard` the invariant (`else CapacityExceeded`).
  4. `Db.updateOptimistic` (`Conflict` -> `409 CONCURRENT_UPDATE`) + `Db.insert`.
  5. `Db.txCommit(tx)` (map `DbIo` on commit to `409 CONCURRENT_UPDATE` if serializable contention can occur).

---

## 5. Known Boundaries in v0.3

- `int` values at runtime are 32-bit signed integers (JSON boundary validation handles arbitrary-size literals and emits `OUT_OF_RANGE`).
- No built-in list `map`/`fold` combinators; use `Db.sumInt` / `Db.sumDec` / `Db.count` for aggregations.
- Prefer top-level port calls rather than nesting port calls inside `if`/`match` branches (nested port calls are preserved from DCE, and return an outcome wrapper).

---

## 6. Recommended Workflow

1. Read `examples/inventory.ros` and compare the target API spec against this primer.
2. Write the complete `.ros` file in one pass (`schema` with `@open`/`@internal`/`date`, `policy`, `artifact` + `on http fallback`, `topology` with `serve *`).
3. Run `check` until `"status":"OK"`, fixing only the node named in `origin`.
4. Compile (`compile --target jvm:21`), start on `SERVER_PORT`, and run the black-box suite.
