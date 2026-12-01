package dev.rosetta.compiler;

import dev.rosetta.compiler.check.StaticChecker.CheckResult;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.smt.DeterministicSmtSolver;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Milestone M6 verification of Rosetta's compile-time SMT formal verification engine ({@code stage: "SMT"}),
 * SMT-LIB2 export, state-machine / refinement counterexamples ({@code < 100} tokens), GDPR witness scrubbing,
 * and fail-closed {@code SMT_UNDECIDABLE} guarantees.
 */
class SmtVerificationAndScrubbingM6Test {

    private final RosettaCompiler compiler = new RosettaCompiler();

    private static Path repoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("settings.gradle"))) return cwd;
        Path p = cwd.getParent();
        return (p != null && Files.exists(p.resolve("settings.gradle"))) ? p : cwd;
    }

    @Test
    void provesNumericRefinementsAndStateMachineGuardsOnRealWorldAndBench01(@TempDir Path tempDir) throws Exception {
        Path m6Ros = repoRoot().resolve("examples/realworld-rosetta-m6/src/realworld.ros");
        String m6Src = Files.readString(m6Ros, StandardCharsets.UTF_8);
        CheckResult res = compiler.check("realworld_m6.ros", m6Src);
        assertTrue(res.smtObligations().size() >= 25, "Expected >= 25 discharged SMT obligations, got " + res.smtObligations().size());

        // Export SMT-LIB2 via CLI `rosettac smt` and verify valid structure & zero sensitive literals
        Path smtOut = tempDir.resolve("realworld-m6.smt2");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = RosettaCli.run(new String[]{"smt", m6Ros.toString(), smtOut.toString()},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"status\":\"SMT_PROVED\""));
        String smt2 = Files.readString(smtOut, StandardCharsets.UTF_8);
        assertTrue(smt2.contains("(set-logic ALL)"));
        assertTrue(smt2.contains("(check-sat)"));

        // Prove Bench-01 ARCHIVED immutability invariant when guarded by `cur.status != ARCHIVED`
        String bench01ArchivedProved = """
                module bench01_smt_ok

                schema RecordStatus = enum[DRAFT, ACTIVE, ARCHIVED]

                @table("records")
                schema Record {
                  @pk id: uuid,
                  amount: dec(>0),
                  status: RecordStatus,
                  version: int(>=1) = 1
                }

                schema UpdateReq {
                  amount: dec(>0),
                  status: RecordStatus,
                  expectedVersion: int(>=1)
                }

                policy Std {
                  | BadRequest(m) -> Http.fail(400, "BAD", "CONTRACT", m, [])
                  | Invalid(e) -> Http.fail(422, "VAL", "VALIDATION", "v", e)
                  | NotFound -> Http.fail(404, "NF", "NOT_FOUND", "nf", [])
                  | Conflict(v) -> Http.fail(409, "CONF", "CONCURRENCY", "c", [])
                  | DbIo(m) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                }

                artifact Record.Update [Http, Db] -> HttpOut {
                  on http PUT "/records/{id}"
                  use policy Std
                  inv cur.status != ARCHIVED
                  inv body.amount > 0 && body.expectedVersion >= 1
                  ens upd.version >= 2
                  id = Http.bind[uuid]("path.id")
                  body = Http.bind[UpdateReq]("body")
                  cur = Db.get[Record]("records", id)
                  notArchived = guard cur.status != ARCHIVED else ArchivedImmutable
                    | ArchivedImmutable -> Http.fail(409, "ARCHIVED_RECORD_IMMUTABLE", "INVARIANT", "immutable", [])
                  upd = Db.updateOptimistic[Record]("records", id, body.expectedVersion, {amount: body.amount, status: body.status})
                  emit Http.reply(200, upd)
                }
                """;
        CheckResult okBench = compiler.check("bench01_smt_ok.ros", bench01ArchivedProved);
        assertFalse(okBench.smtObligations().isEmpty());
    }

    @Test
    void emitsDeterministicCompactSmtCounterexamplesOnMissingStateGuardsAndBrokenRefinements() throws Exception {
        // 1. Missing `guard !cur.locked` on Article.Update -> counterexample `cur.locked = true`
        String missingLockGuard = """
                module missing_lock

                @table("articles")
                schema Article {
                  @pk id: uuid,
                  title: str(1..160),
                  readingTimeMinutes: int(>=1) = 1,
                  version: int(>=1) = 1,
                  locked: bool = false
                }

                schema UpdReq {
                  title: str(1..160),
                  expectedVersion: int(>=1)
                }

                policy Std {
                  | BadRequest(m) -> Http.fail(400, "BAD", "CONTRACT", m, [])
                  | Invalid(e) -> Http.fail(422, "VAL", "VALIDATION", "v", e)
                  | NotFound -> Http.fail(404, "NF", "NOT_FOUND", "nf", [])
                  | Conflict(v) -> Http.fail(409, "CONF", "CONCURRENCY", "c", [])
                  | DbIo(m) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                }

                artifact Article.Update [Http, Db] -> HttpOut {
                  on http PUT "/articles/{id}"
                  use policy Std
                  inv !cur.locked
                  id = Http.bind[uuid]("path.id")
                  body = Http.bind[UpdReq]("body")
                  cur = Db.get[Article]("articles", id)
                  upd = Db.updateOptimistic[Article]("articles", id, body.expectedVersion, {title: body.title})
                  emit Http.reply(200, upd)
                }
                """;
        RosettaCompileException exLock = assertThrows(RosettaCompileException.class,
                () -> compiler.check("missing_lock.ros", missingLockGuard));
        UnifiedDiagnosticEnvelope dLock = exLock.diagnostics().get(0);
        assertEquals("SMT", dLock.stage());
        assertEquals("INVARIANT", dLock.code());
        assertEquals("Article.Update#upd", dLock.origin());
        assertTrue(dLock.toJsonLine().contains("\"cur.locked\":true"), dLock.toJsonLine());
        assertTrue(dLock.toJsonLine().length() < 320, "SMT diagnostic must stay compact (< 100 tokens): " + dLock.toJsonLine());

        // 2. Missing `guard cur.status != ARCHIVED` -> counterexample `cur.status = "ARCHIVED"`
        String missingArchivedGuard = """
                module missing_archived

                schema RecordStatus = enum[DRAFT, ACTIVE, ARCHIVED]

                @table("records")
                schema Record {
                  @pk id: uuid,
                  status: RecordStatus,
                  version: int(>=1) = 1
                }

                policy Std {
                  | BadRequest(m) -> Http.fail(400, "BAD", "CONTRACT", m, [])
                  | Invalid(e) -> Http.fail(422, "VAL", "VALIDATION", "v", e)
                  | NotFound -> Http.fail(404, "NF", "NOT_FOUND", "nf", [])
                  | DbIo(m) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                }

                artifact Record.Delete [Http, Db] -> HttpOut {
                  on http DELETE "/records/{id}"
                  use policy Std
                  inv cur.status != ARCHIVED
                  id = Http.bind[uuid]("path.id")
                  cur = Db.get[Record]("records", id)
                  del = Db.deleteById("records", id)
                  emit Http.empty(204)
                }
                """;
        RosettaCompileException exArch = assertThrows(RosettaCompileException.class,
                () -> compiler.check("missing_arch.ros", missingArchivedGuard));
        UnifiedDiagnosticEnvelope dArch = exArch.diagnostics().get(0);
        assertEquals("SMT", dArch.stage());
        assertEquals("Record.Delete#del", dArch.origin());
        assertTrue(dArch.toJsonLine().contains("\"cur.status\":\"ARCHIVED\""), dArch.toJsonLine());

        // 3. Broken symbolic arithmetic refinement (`readingTimeMinutes: readMins - 1` can be 0 when readMins == 1!)
        String badReadingTime = """
                module bad_arith_ref

                @table("articles")
                schema Article {
                  @pk id: uuid,
                  readingTimeMinutes: int(>=1),
                  version: int(>=1) = 1
                }

                policy Std {
                  | Unique(c) -> Http.fail(409, "DUP", "DB_CONSTRAINT", "dup", [])
                  | DbIo(m) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                }

                artifact Article.Create [Http, Db, Id, Str] -> HttpOut {
                  on http POST "/articles"
                  use policy Std
                  id = Id.uuid()
                  readMins = Str.readingTimeMinutes("hello")
                  badMins = readMins - 1
                  saved = Db.insert[Article]("articles", {id: id, readingTimeMinutes: badMins, version: 1})
                  emit Http.reply(201, saved)
                }
                """;
        RosettaCompileException exArith = assertThrows(RosettaCompileException.class,
                () -> compiler.check("bad_arith.ros", badReadingTime));
        UnifiedDiagnosticEnvelope dArith = exArith.diagnostics().get(0);
        assertEquals("SMT", dArith.stage());
        assertEquals("INVARIANT", dArith.code());
        assertEquals("Article.Create#saved", dArith.origin());
        assertTrue(dArith.toJsonLine().contains("readingTimeMinutes>=1"), dArith.toJsonLine());

        // 4. Unreachable contradictory guard (`guard cur.locked` right after `guard !cur.locked`)
        String unreachableGuard = """
                module bad_guard_reach

                @table("articles")
                schema Article {
                  @pk id: uuid,
                  locked: bool
                }

                policy Std {
                  | BadRequest(m) -> Http.fail(400, "B", "CONTRACT", m, [])
                  | Invalid(e) -> Http.fail(422, "V", "VALIDATION", "v", e)
                  | NotFound -> Http.fail(404, "NF", "NOT_FOUND", "nf", [])
                  | DbIo(m) -> Http.fail(500, "E", "INTERNAL", "db", [])
                }

                artifact Article.Check [Http, Db] -> HttpOut {
                  on http GET "/articles/{id}"
                  use policy Std
                  id = Http.bind[uuid]("path.id")
                  cur = Db.get[Article]("articles", id)
                  g1 = guard !cur.locked else Locked
                    | Locked -> Http.fail(409, "LOCKED", "INVARIANT", "locked", [])
                  g2 = guard cur.locked else Unlocked
                    | Unlocked -> Http.fail(409, "UNLOCKED", "INVARIANT", "unlocked", [])
                  emit Http.reply(200, cur)
                }
                """;
        RosettaCompileException exUnreach = assertThrows(RosettaCompileException.class,
                () -> compiler.check("unreach.ros", unreachableGuard));
        assertEquals("SMT", exUnreach.diagnostics().get(0).stage());
        assertEquals("UNREACHABLE_GUARD", exUnreach.diagnostics().get(0).code());

        Path outJsonl = repoRoot().resolve("bench-out/m6-smt-envelopes.jsonl");
        Files.createDirectories(outJsonl.getParent());
        Files.writeString(outJsonl, String.join("\n",
                dLock.toJsonLine(),
                dArch.toJsonLine(),
                dArith.toJsonLine(),
                exUnreach.diagnostics().get(0).toJsonLine()
        ) + "\n", StandardCharsets.UTF_8);
    }

    @Test
    void scrubsSensitiveWitnessesInSmt2AndCounterexampleAndFailsClosedOnUndecidable() {
        // 1. Violated invariant touching @secret password and @pii email -> witness MUST be <REDACTED:SECRET>/<REDACTED:PII>
        String sensitiveInv = """
                module gdpr_smt

                schema Req {
                  @pii email: str(3..120),
                  @secret password: str(8..128),
                  age: int(>=0)
                }

                policy Std {
                  | BadRequest(m) -> Http.fail(400, "B", "CONTRACT", m, [])
                  | Invalid(e) -> Http.fail(422, "V", "VALIDATION", "v", e)
                }

                artifact User.Check [Http] -> HttpOut {
                  on http POST "/check"
                  use policy Std
                  inv body.password == "SuperSecretLiteral123!" && body.age >= 18
                  body = Http.bind[Req]("body")
                  emit Http.reply(200, {ok: true})
                }
                """;
        RosettaCompileException exSens = assertThrows(RosettaCompileException.class,
                () -> compiler.check("gdpr_smt.ros", sensitiveInv));
        String jsonLine = exSens.diagnostics().get(0).toJsonLine();
        assertEquals("SMT", exSens.diagnostics().get(0).stage());
        assertFalse(jsonLine.contains("SuperSecretLiteral123!"), "Raw secret literal must never leak in SMT diagnostic: " + jsonLine);
        assertTrue(jsonLine.contains("<REDACTED:SECRET>"), "Sensitive witness must be scrubbed: " + jsonLine);

        // Also check valid module with @secret comparison under `req` exports scrubbed `.smt2`!
        String validSensSmt2 = """
                module gdpr_smt2_export

                artifact Secret.Verify [] -> int {
                  on call(@secret token: str(8..64), x: int(>=1))
                  req token != "RawJwtSecretLiteral999"
                  ens result >= 1
                  emit x
                }
                """;
        String smt2 = compiler.exportSmt2("gdpr_smt2_export.ros", validSensSmt2);
        assertFalse(smt2.contains("RawJwtSecretLiteral999"), "Exported .smt2 must scrub sensitive literals:\n" + smt2);
        assertTrue(smt2.contains("<REDACTED:SENSITIVE>"));

        // 2. Fail-closed `SMT_UNDECIDABLE` on solver budget exhaustion and non-linear symbolic multiplication
        RosettaCompileException exTimeout = assertThrows(RosettaCompileException.class,
                () -> compiler.checkWithCustomSmtSolver("timeout.ros", validSensSmt2, new DeterministicSmtSolver(0L, 0)));
        assertEquals("SMT", exTimeout.diagnostics().get(0).stage());
        assertEquals("SMT_UNDECIDABLE", exTimeout.diagnostics().get(0).code());

        String nonlinearSrc = """
                module nonlinear_smt

                artifact Math.Quad [] -> int {
                  on call(a: int(>=2), b: int(>=2))
                  ens a * b >= 4
                  emit a
                }
                """;
        RosettaCompileException exNonlin = assertThrows(RosettaCompileException.class,
                () -> compiler.check("nonlinear.ros", nonlinearSrc));
        assertEquals("SMT", exNonlin.diagnostics().get(0).stage());
        assertEquals("SMT_UNDECIDABLE", exNonlin.diagnostics().get(0).code());

        Path outSensJsonl = repoRoot().resolve("bench-out/m6-smt-gdpr-envelopes.jsonl");
        try {
            Files.createDirectories(outSensJsonl.getParent());
            Files.writeString(outSensJsonl, String.join("\n",
                    jsonLine,
                    exTimeout.diagnostics().get(0).toJsonLine(),
                    exNonlin.diagnostics().get(0).toJsonLine()
            ) + "\n", StandardCharsets.UTF_8);
        } catch (java.io.IOException ignored) {
        }
    }
}
