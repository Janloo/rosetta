package dev.rosetta.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.jvm.RuntimeSupportTemplate;
import dev.rosetta.compiler.check.MarangetExhaustivenessChecker;
import dev.rosetta.compiler.check.MarangetExhaustivenessChecker.ExhaustivenessReport;
import dev.rosetta.compiler.check.RefinementValidator;
import dev.rosetta.compiler.check.RefinementValidator.ConstVal;
import dev.rosetta.compiler.check.StaticChecker.CheckResult;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.FieldDescriptor;
import dev.rosetta.runtime.core.FieldKind;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.SchemaDescriptor;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Unit;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayCapsuleRecorder;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.ExtPortAdapter;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.TracingPorts;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.fs.NioFsPort;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.LoomHttpServer;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.JvmSha256Port;
import dev.rosetta.runtime.port.mem.MemDbPort;
import dev.rosetta.runtime.port.mem.MemFsPort;
import dev.rosetta.runtime.port.mem.MemHttpPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RosettaCliAndFormalVerificationTest {

    private final RosettaCompiler compiler = new RosettaCompiler();

    private static String readResource(String path) throws IOException {
        try (InputStream in = RosettaCliAndFormalVerificationTest.class.getResourceAsStream(path)) {
            Objects.requireNonNull(in, "Missing resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("settings.gradle"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.exists(parent.resolve("settings.gradle"))) {
            return parent;
        }
        return cwd;
    }

    @Test
    void cliExercisesAllSubcommandsAndInvalidArgsUsage(@TempDir Path tempDir) throws Exception {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);

        // Usage / invalid command paths
        assertEquals(2, RosettaCli.run(null, out, err));
        assertEquals(2, RosettaCli.run(new String[0], out, err));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Usage: rosettac"));
        errBuf.reset();

        assertEquals(2, RosettaCli.run(new String[]{"bogus"}, out, err));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Unknown command: bogus"));
        errBuf.reset();

        assertEquals(2, RosettaCli.run(new String[]{"check"}, out, err));
        assertEquals(2, RosettaCli.run(new String[]{"fmt"}, out, err));
        assertEquals(2, RosettaCli.run(new String[]{"patch", "a.ros"}, out, err));
        assertEquals(2, RosettaCli.run(new String[]{"compile", "a.ros"}, out, err));
        assertEquals(2, RosettaCli.run(new String[]{"replay", "a.ros"}, out, err));
        assertEquals(2, RosettaCli.run(new String[]{"stub-maven", "P", "c"}, out, err));

        // Unexpected I/O exception -> BUG_INTERNAL JSON
        errBuf.reset();
        assertEquals(1, RosettaCli.run(new String[]{"check", tempDir.resolve("missing.ros").toString()}, out, err));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("\"code\":\"BUG_INTERNAL\""));

        // check valid + invalid
        String minimalSrc = readResource("/fixtures/valid/minimal_service.ros");
        Path validRos = tempDir.resolve("minimal_service.ros");
        Files.writeString(validRos, minimalSrc, StandardCharsets.UTF_8);

        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{"check", validRos.toString()}, out, err));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("\"module\":\"minimal_service\""));

        // Also exercise main() on exit-0 path
        PrintStream origOut = System.out;
        try {
            System.setOut(out);
            RosettaCli.main(new String[]{"check", validRos.toString()});
        } finally {
            System.setOut(origOut);
        }

        Path invalidRos = tempDir.resolve("bad.ros");
        Files.writeString(invalidRos, readResource("/fixtures/invalid/dag_cycle.ros"), StandardCharsets.UTF_8);
        errBuf.reset();
        assertEquals(1, RosettaCli.run(new String[]{"check", invalidRos.toString()}, out, err));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("\"code\":\"DAG_CYCLE\""));

        // fmt stdout & --write
        Path unformatted = tempDir.resolve("messy.ros");
        Files.writeString(unformatted, "module messy\r\nartifact A.Run [] -> int {\r\non call()\r\nemit 1\r\n}\r\n", StandardCharsets.UTF_8);
        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{"fmt", unformatted.toString()}, out, err));
        assertFalse(outBuf.toString(StandardCharsets.UTF_8).contains("\r"));
        assertEquals(0, RosettaCli.run(new String[]{"fmt", unformatted.toString(), "--write"}, out, err));
        String rewritten = Files.readString(unformatted, StandardCharsets.UTF_8);
        assertFalse(rewritten.contains("\r"));
        assertTrue(rewritten.contains("  on call()"));

        // patch with mnt_sample.ndjson (stdout and file output)
        Path patchFile = tempDir.resolve("mnt_sample.ndjson");
        Files.writeString(patchFile, readResource("/fixtures/patches/mnt_sample.ndjson"), StandardCharsets.UTF_8);
        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{"patch", validRos.toString(), patchFile.toString()}, out, err));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("defaultCurrency = \"EUR\""));

        Path patchedOut = tempDir.resolve("patched.ros");
        assertEquals(0, RosettaCli.run(new String[]{"patch", validRos.toString(), patchFile.toString(), patchedOut.toString()}, out, err));
        assertTrue(Files.readString(patchedOut, StandardCharsets.UTF_8).contains("UpdateRejected"));

        // compile <file.ros> <out.jar>
        Path jarOut = tempDir.resolve("service.jar");
        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{"compile", validRos.toString(), jarOut.toString()}, out, err));
        assertTrue(Files.exists(jarOut));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("\"status\":\"COMPILED\""));

        // replay: REPLAY_OK + missing artifact + fault diagnostic
        CompiledJvmUnit unit = compiler.compileToJvm("minimal_service.ros", minimalSrc);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        EvidenceVector purePorts = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        @SuppressWarnings("unchecked")
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        ExecutionTraceBuffer okTrace = new ExecutionTraceBuffer();
        EvidenceVector okTraced = TracingPorts.wrap(purePorts, okTrace);
        HttpIngress healthIn = new HttpIngress("GET", "/health", Map.of(), Map.of(), "", Map.of());
        artifacts.get("Health.Check").invoke(okTraced, okTrace, healthIn);
        ReplayCapsule okCap = ReplayCapsuleRecorder.recordFault(
                "Health.Check", unit.dagIndex().artifact("Health.Check").artifactHash(),
                1L, healthIn, okTrace, unit.dagIndex(), null);
        Path okCapFile = tempDir.resolve("ok-cap.json");
        Files.writeString(okCapFile, okCap.toJson(), StandardCharsets.UTF_8);

        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{"replay", validRos.toString(), okCapFile.toString()}, out, err));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("\"status\":\"REPLAY_OK\""));

        ReplayCapsule unknownArtCap = new ReplayCapsule(
                ReplayCapsule.VERSION, "cap:deadbeef", "NoSuch.Artifact", "h:0", 1L,
                healthIn, List.of(), "n0", okCap.expectedDiagnostic());
        Path badCapFile = tempDir.resolve("bad-art-cap.json");
        Files.writeString(badCapFile, unknownArtCap.toJson(), StandardCharsets.UTF_8);
        errBuf.reset();
        assertEquals(1, RosettaCli.run(new String[]{"replay", validRos.toString(), badCapFile.toString()}, out, err));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Artifact not found in module"));

        // stub-maven (with and without opsCsv)
        String classRel = SampleBridgeLib.class.getName().replace('.', '/') + ".class";
        byte[] clsBytes;
        try (InputStream in = SampleBridgeLib.class.getClassLoader().getResourceAsStream(classRel)) {
            clsBytes = Objects.requireNonNull(in).readAllBytes();
        }
        Path libJar = tempDir.resolve("pdf-lib.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(libJar))) {
            jos.putNextEntry(new JarEntry(classRel));
            jos.write(clsBytes);
            jos.closeEntry();
        }
        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{
                "stub-maven", "PdfPort", "org.example:pdf:1.0", libJar.toString(), "renderPdf"
        }, out, err));
        String filteredStub = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(filteredStub.contains("op renderPdf"));
        assertFalse(filteredStub.contains("findWatermark"));

        outBuf.reset();
        assertEquals(0, RosettaCli.run(new String[]{
                "stub-maven", "PdfPort", "org.example:pdf:1.0", libJar.toString(), "   "
        }, out, err));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("op findWatermark"));
    }

    @Test
    void refinementValidatorCoversIntDecStrBoundsRegexSpreadAndOpt() {
        // Valid bounds across int, dec, str, spread, field access, arithmetic & boolean folding
        String validRef = """
                module ref_valid

                schema Box {
                  a: int(>0),
                  b: int(>=5),
                  c: int(<20),
                  d: int(<=10),
                  r: int(1..10),
                  da: dec(>0),
                  db: dec(>=0.5),
                  dc: dec(<100.0),
                  dd: dec(<=50.0),
                  s: str(2..8, ~"^[A-Z]+$"),
                  s2: str(>1, <5),
                  s3: str(>=2, <=4),
                  tag: str(1..20)
                }

                artifact Box.Check [] -> Box {
                  on call()
                  base = {a: 1 + 1, b: 2 * 3, c: 19 - 1, d: 10, r: (2 + 3), da: 1.5 + 0.5, db: 0.5, dc: 99.5, dd: 50.0, s: "AB" + "C", s2: "xy", s3: "ok", tag: "v1"}
                  derived = {...base, a: base.a + 1}
                  okCmp = (10 > 2) && (2 < 10) && (5 >= 5) && (5 <= 5) && (1 == 1) && (1 != 2) && !(1 == 2)
                  emit derived
                }
                """;
        CheckResult res = compiler.check("ref_valid.ros", validRef);
        assertNotNull(res.checkedArtifacts().get("Box.Check"));

        // Violations via RosettaCompiler.check
        assertRefinementViolation("schema S { v: int(>5) }", "{v: 5}");
        assertRefinementViolation("schema S { v: int(>=5) }", "{v: 4}");
        assertRefinementViolation("schema S { v: int(<10) }", "{v: 10}");
        assertRefinementViolation("schema S { v: int(<=10) }", "{v: 11}");
        assertRefinementViolation("schema S { v: int(3..6) }", "{v: 2}");
        assertRefinementViolation("schema S { v: int(3..6) }", "{v: 7}");

        assertRefinementViolation("schema S { v: dec(>0) }", "{v: 0.0}");
        assertRefinementViolation("schema S { v: dec(>=1.5) }", "{v: 1.0}");
        assertRefinementViolation("schema S { v: dec(<5.0) }", "{v: 5.0}");
        assertRefinementViolation("schema S { v: dec(<=5.0) }", "{v: 5.1}");

        assertRefinementViolation("schema S { v: str(3..5) }", "{v: \"ab\"}");
        assertRefinementViolation("schema S { v: str(3..5) }", "{v: \"abcdef\"}");
        assertRefinementViolation("schema S { v: str(>=2, <=4, ~\"^[a-z]+$\") }", "{v: \"AB\"}");

        // Record spread + field propagation + negative unary folding
        String negSpreadFail = """
                module neg_spread
                schema Rec { amount: dec(>0) }
                artifact R.Fail [] -> Rec {
                  on call()
                  x = {amount: 10.0}
                  y = {...x, amount: -x.amount}
                  emit y
                }
                """;
        RosettaCompileException negEx = assertThrows(
                RosettaCompileException.class, () -> compiler.check("neg_spread.ros", negSpreadFail));
        assertEquals("SMT", negEx.primaryDiagnostic().stage());
        assertEquals("INVARIANT", negEx.primaryDiagnostic().code());

        // Direct unit coverage for OptType, Long unary -, BigDecimal binary ops, nested RecordType path
        ExprAst negLongExpr = new ExprAst.UnaryExpr("-", new ExprAst.LiteralExpr(new LiteralAst.IntLit(5L, "5")));
        assertEquals(-5L, ((ConstVal.Scalar) RefinementValidator.evalConst(negLongExpr, Map.of())).value());

        ExprAst bdLeft = new ExprAst.LiteralExpr(new LiteralAst.DecLit(new BigDecimal("4.0"), "4.0"));
        ExprAst bdRight = new ExprAst.LiteralExpr(new LiteralAst.DecLit(new BigDecimal("2.0"), "2.0"));
        for (String op : List.of("+", "-", "*", ">", ">=", "<", "<=", "==", "!=")) {
            assertTrue(RefinementValidator.evalConst(new ExprAst.BinaryExpr(op, bdLeft, bdRight), Map.of()) instanceof ConstVal.Scalar);
        }
        assertEquals(ConstVal.Unknown.INSTANCE,
                RefinementValidator.evalConst(new ExprAst.BinaryExpr("/", bdLeft, bdRight), Map.of()));
        assertEquals(ConstVal.Unknown.INSTANCE,
                RefinementValidator.evalConst(new ExprAst.BinaryExpr("/",
                        new ExprAst.LiteralExpr(new LiteralAst.IntLit(4L, "4")),
                        new ExprAst.LiteralExpr(new LiteralAst.IntLit(2L, "2"))), Map.of()));

        HirType.RecordType nestedRec = new HirType.RecordType("Outer", null, false, List.of(
                new FieldSpec("inner", new HirType.OptType(new HirType.PrimType(PrimKind.INT,
                        new RefinementSpec(null, null, null, null, null, null, null, null, 1L, 5L))),
                        null, Sensitivity.NONE, false, null)
        ));
        ConstVal nestedOk = new ConstVal.RecordMap(Map.of("inner", new ConstVal.Scalar(3)));
        RefinementValidator.checkExprRefinement("A.B", "n1", "", nestedOk, nestedRec);
        RefinementValidator.checkExprRefinement("A.B", "n1", "", ConstVal.Unknown.INSTANCE, nestedRec);

        ConstVal nestedBad = new ConstVal.RecordMap(Map.of("inner", new ConstVal.Scalar(99)));
        RosettaCompileException nestedEx = assertThrows(RosettaCompileException.class,
                () -> RefinementValidator.checkExprRefinement("A.B", "n1", "", nestedBad, nestedRec));
        assertEquals("inner", nestedEx.primaryDiagnostic().cause().get("field"));
    }

    private void assertRefinementViolation(String schemaDecl, String emitLiteral) {
        String src = "module ref_fail\n" + schemaDecl + "\nartifact A.Fail [] -> S {\n  on call()\n  emit " + emitLiteral + "\n}\n";
        RosettaCompileException ex = assertThrows(RosettaCompileException.class, () -> compiler.check("ref_fail.ros", src));
        assertEquals("SMT", ex.primaryDiagnostic().stage());
        assertEquals("INVARIANT", ex.primaryDiagnostic().code());
    }

    @Test
    void marangetExhaustivenessCheckerCoversClosedConstructorsPortErrorsWildcardsAndGuards() {
        // Direct MarangetExhaustivenessChecker unit tests
        ExhaustivenessReport portForbiddenWild = MarangetExhaustivenessChecker.checkPortErrorArms(
                List.of("NotFound", "Conflict", "DbIo"), List.of("Check"),
                List.of(new PatternAst.WildcardPat()));
        assertFalse(portForbiddenWild.exhaustive());
        assertTrue(portForbiddenWild.forbiddenErrorWildcard());

        ExhaustivenessReport portAllowedWild = MarangetExhaustivenessChecker.checkPortErrorArms(
                List.of("NotFound", "DbIo"), List.of("Check"),
                List.of(
                        new PatternAst.VariantPat("NotFound", false, List.of()),
                        new PatternAst.WildcardPat(),
                        new PatternAst.WildcardPat(),
                        new PatternAst.VariantPat("Bogus", false, List.of()),
                        new PatternAst.VariantPat("NotFound", false, List.of())
                ));
        assertTrue(portAllowedWild.exhaustive());
        assertFalse(portAllowedWild.forbiddenErrorWildcard());
        assertTrue(portAllowedWild.redundantArms().contains("_"));
        assertTrue(portAllowedWild.redundantArms().contains("Bogus"));
        assertTrue(portAllowedWild.redundantArms().contains("NotFound"));

        ExhaustivenessReport closedEnum = MarangetExhaustivenessChecker.checkClosedConstructors(
                List.of("A", "B"),
                List.of(
                        new PatternAst.VariantPat("A", false, List.of()),
                        new PatternAst.VariantPat("B", false, List.of()),
                        new PatternAst.WildcardPat()
                ));
        assertTrue(closedEnum.exhaustive());
        assertEquals(List.of("_"), closedEnum.redundantArms());

        ExhaustivenessReport closedWild = MarangetExhaustivenessChecker.checkClosedConstructors(
                List.of("true", "false"),
                List.of(
                        new PatternAst.LiteralPat(new LiteralAst.BoolLit(true)),
                        new PatternAst.WildcardPat(),
                        new PatternAst.LiteralPat(new LiteralAst.BoolLit(false))
                ));
        assertTrue(closedWild.exhaustive());
        assertEquals(List.of("false"), closedWild.redundantArms());

        ExhaustivenessReport litPats = MarangetExhaustivenessChecker.checkClosedConstructors(
                List.of("1", "1.5", "hi"),
                List.of(
                        new PatternAst.LiteralPat(new LiteralAst.IntLit(1L, "1")),
                        new PatternAst.LiteralPat(new LiteralAst.DecLit(new BigDecimal("1.5"), "1.5")),
                        new PatternAst.LiteralPat(new LiteralAst.StrLit("hi"))
                ));
        assertTrue(litPats.exhaustive());

        // End-to-end match on opt (missing None)
        String optMissingNone = """
                module opt_missing
                artifact A.Opt [] -> int {
                  on call(x: opt[int])
                  v = match x { | Some(n) -> n }
                  emit v
                }
                """;
        RosettaCompileException optEx = assertThrows(RosettaCompileException.class, () -> compiler.check("opt.ros", optMissingNone));
        assertEquals("UNHANDLED_ERROR_VARIANT", optEx.primaryDiagnostic().code());

        // Redundant arm in match
        String redundantMatch = """
                module red_match
                schema S = enum[OPEN, CLOSED]
                artifact A.Red [] -> int {
                  on call(s: S)
                  v = match s { | OPEN -> 1 | OPEN -> 2 | CLOSED -> 3 }
                  emit v
                }
                """;
        RosettaCompileException redEx = assertThrows(RosettaCompileException.class, () -> compiler.check("red.ros", redundantMatch));
        assertEquals("CONTRACT", redEx.primaryDiagnostic().code());

        // Match over union, opt, bool, and valid exhaustive guard
        String unionAndGuard = """
                module union_guard
                schema Ev = union { Created(id: str), Deleted(code: int) }
                artifact A.Ok [] -> int {
                  on call(ev: Ev, maybe: opt[int], flag: bool)
                  g = guard flag else Forbidden
                    | Forbidden -> 0
                  a = match ev { | Created(id) -> 1 | Deleted(c) -> c }
                  b = match maybe { | Some(n) -> n | None -> 0 }
                  c = match flag { | true -> 10 | false -> 20 }
                  emit a + b + c
                }
                """;
        assertNotNull(compiler.check("union_guard.ros", unionAndGuard));

        // Guard missing error arm
        String guardMissingArm = """
                module guard_missing
                artifact A.Guard [] -> int {
                  on call(flag: bool)
                  g = guard flag else Forbidden
                  emit 1
                }
                """;
        RosettaCompileException gEx = assertThrows(RosettaCompileException.class, () -> compiler.check("gm.ros", guardMissingArm));
        assertEquals("UNHANDLED_ERROR_VARIANT", gEx.primaryDiagnostic().code());

        // Guard statically false
        String guardStaticFalse = """
                module guard_false
                artifact A.GuardFalse [] -> int {
                  on call()
                  g = guard 1 > 5 else Never
                    | Never -> 0
                  emit 1
                }
                """;
        RosettaCompileException gfEx = assertThrows(RosettaCompileException.class, () -> compiler.check("gf.ros", guardStaticFalse));
        assertEquals("SMT", gfEx.primaryDiagnostic().stage());
        assertEquals("INVARIANT", gfEx.primaryDiagnostic().code());

        // Forbidden error wildcard when > 1 required variants remain
        String forbiddenWildPort = """
                module wild_port
                @table("recs")
                schema Rec { @pk id: uuid, title: str, version: int }
                artifact A.Upd [Db] -> int {
                  on call(id: uuid)
                  u = Db.updateOptimistic[Rec]("recs", id, 1, {title: "x"})
                    | _ -> 0
                  emit 1
                }
                """;
        RosettaCompileException fwEx = assertThrows(RosettaCompileException.class, () -> compiler.check("fw.ros", forbiddenWildPort));
        assertEquals("UNHANDLED_ERROR_VARIANT", fwEx.primaryDiagnostic().code());
    }

    @Test
    void staticCheckerCoversLinearityTypeMismatchesPageQueriesAndPrivacyEdgeCases() {
        // @linear Db.txBegin without Db.txCommit -> LINEARITY_VIOLATION
        String unconsumedTx = """
                module tx_leak
                artifact Tx.Leak [Db] -> int {
                  on call()
                  tx = Db.txBegin()
                    | DbIo(msg) -> 0
                  emit 1
                }
                """;
        RosettaCompileException txEx = assertThrows(RosettaCompileException.class, () -> compiler.check("tx_leak.ros", unconsumedTx));
        assertEquals("LINEARITY_VIOLATION", txEx.primaryDiagnostic().code());

        // @linear returned via emit consumes it cleanly
        String linearEmit = """
                module tx_emit
                @linear
                schema Token { val: int }
                artifact Tok.Pass [] -> Token {
                  on call(t: Token)
                  emit t
                }
                """;
        assertNotNull(compiler.check("tx_emit.ros", linearEmit));

        // Valid Db.queryPage, Db.deleteById, Http.empty(204), Http.reply with headers, 5-arg Http.fail, Page fields
        String fullOps = """
                module full_ops
                @table("items")
                schema Item { @pk id: uuid, name: str }
                artifact Ops.All [Http, Db] -> HttpOut {
                  on http GET "/ops/{id}"
                  id = Http.bind[uuid]("path.id")
                    | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", "CONTRACT", msg, [])
                    | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
                  pg = Db.queryPage[Item]("items", {}, 0, 10)
                    | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
                  total = pg.totalItems + pg.totalPages + pg.page + pg.size
                  items = pg.items
                  del = Db.deleteById("items", id)
                    | NotFound -> Http.fail(404, "NOT_FOUND", "missing")
                    | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
                  out = if total > 0 then Http.reply(200, items) else Http.empty(204)
                  emit out
                }
                artifact Ops.WithHeaders [Http] -> HttpOut {
                  on call(hdrs: map[str, str])
                  emit Http.reply(200, "ok", hdrs)
                }
                """;
        assertNotNull(compiler.check("full_ops.ros", fullOps));

        // Edge-case compile errors
        assertTypeContractError("""
                module m
                artifact A.Arith [] -> int {
                  on call()
                  emit "a" - 1
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.Bool [] -> bool {
                  on call()
                  emit 1 && true
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.Cmp [] -> bool {
                  on call()
                  emit "a" < 1
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.Rec [] -> int {
                  on call()
                  r = {x: 1}
                  emit r.missing
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.Unbound [] -> int {
                  on call()
                  emit ghostVar
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.BadPort [GhostPort] -> int {
                  on call()
                  emit 1
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.PureErr [] -> int {
                  on call()
                  x = 1 + 2
                    | Bad -> 0
                  emit x
                }
                """);
        assertTypeContractError("""
                module m
                artifact A.Arity [Db] -> int {
                  on call()
                  d = Db.deleteById("items")
                    | NotFound -> 0
                    | DbIo(m) -> 0
                  emit 1
                }
                """);
        assertTypeContractError("""
                module m
                @table("items")
                schema Item { @pk id: uuid, name: str }
                artifact A.PageBad [Db] -> int {
                  on call()
                  pg = Db.queryPage[Item]("items", {}, 0, 10)
                    | DbIo(m) -> 0
                  emit pg.noSuchField
                }
                """);

        // URL PII leak on path bind
        String pathPii = """
                module path_pii
                @table("patients")
                schema Patient { @pk id: uuid, @pii ssn: str }
                artifact P.Get [Http] -> HttpOut {
                  on http GET "/p/{id}"
                  s = Http.bind[str]("path.ssn")
                    | BadRequest(m) -> Http.fail(400, "BAD", m)
                    | Invalid(e) -> Http.fail(422, "VAL", e)
                  emit Http.reply(200, s)
                }
                """;
        RosettaCompileException piiEx = assertThrows(RosettaCompileException.class, () -> compiler.check("path_pii.ros", pathPii));
        assertEquals("URL_SENSITIVE_FIELD", piiEx.primaryDiagnostic().code());
    }

    private void assertTypeContractError(String src) {
        RosettaCompileException ex = assertThrows(RosettaCompileException.class, () -> compiler.check("err.ros", src));
        assertNotNull(ex.primaryDiagnostic().origin());
    }

    @Test
    void runtimeSupportTemplateExercisesAllBridgeHelpersAndEdgeCases(@TempDir Path tempDir) throws Exception {
        // Arithmetic + overflow + BigDecimal + String concat
        assertEquals("hello42", RuntimeSupportTemplate.add("hello", 42));
        assertEquals(new BigDecimal("3.5"), RuntimeSupportTemplate.add(new BigDecimal("1.5"), 2));
        assertEquals(5, RuntimeSupportTemplate.add(2, 3));
        assertEquals(Long.valueOf((long) Integer.MAX_VALUE + 5L), RuntimeSupportTemplate.add(Integer.MAX_VALUE, 5));

        assertEquals(new BigDecimal("1.5"), RuntimeSupportTemplate.sub(new BigDecimal("3.5"), 2));
        assertEquals(4, RuntimeSupportTemplate.sub(7, 3));
        assertEquals(Long.valueOf((long) Integer.MIN_VALUE - 5L), RuntimeSupportTemplate.sub(Integer.MIN_VALUE, 5));

        assertEquals(new BigDecimal("6.0"), RuntimeSupportTemplate.mul(new BigDecimal("2.0"), 3));
        assertEquals(12, RuntimeSupportTemplate.mul(3, 4));
        assertEquals(Long.valueOf((long) Integer.MAX_VALUE * 2L), RuntimeSupportTemplate.mul(Integer.MAX_VALUE, 2));

        assertEquals(new BigDecimal("2.500000"), RuntimeSupportTemplate.div(new BigDecimal("5"), 2));
        assertEquals(3, RuntimeSupportTemplate.div(9, 3));
        assertEquals(new BigDecimal("1.5"), RuntimeSupportTemplate.mod(new BigDecimal("5.5"), 2));
        assertEquals(1, RuntimeSupportTemplate.mod(7, 3));

        assertEquals(new BigDecimal("-4.2"), RuntimeSupportTemplate.neg(new BigDecimal("4.2")));
        assertEquals(-7, RuntimeSupportTemplate.neg(7));
        assertEquals(Long.valueOf(-(long) Integer.MIN_VALUE), RuntimeSupportTemplate.neg(Integer.MIN_VALUE));

        // Comparisons
        assertTrue(RuntimeSupportTemplate.cmp("==", 5, 5));
        assertTrue(RuntimeSupportTemplate.cmp("!=", 5, 6));
        assertTrue(RuntimeSupportTemplate.cmp("<", new BigDecimal("1.0"), new BigDecimal("2.0")));
        assertTrue(RuntimeSupportTemplate.cmp("<=", 2, 2));
        assertTrue(RuntimeSupportTemplate.cmp(">", 5, 2));
        assertTrue(RuntimeSupportTemplate.cmp(">=", new BigDecimal("2.0"), 2));
        assertThrows(IllegalArgumentException.class, () -> RuntimeSupportTemplate.cmp("~=", 1, 2));

        // Record/list builders + pattern helpers
        Map<String, Object> baseRec = RuntimeSupportTemplate.buildRecord(null, new Object[]{"a", 1});
        Map<String, Object> spreadRec = RuntimeSupportTemplate.buildRecord(baseRec, new Object[]{"b", 2});
        assertEquals(2, spreadRec.get("b"));
        assertEquals(List.of("x", "y"), RuntimeSupportTemplate.buildList(new Object[]{"x", "y"}));

        Map<String, Object> errFields = new java.util.LinkedHashMap<>();
        errFields.put("constraint", "uq_code");
        errFields.put("field", "code");
        Outcome<Object> errNamed = Outcome.err("Unique", errFields);
        assertTrue(RuntimeSupportTemplate.matchesVariant(errNamed, "Unique"));
        assertTrue(RuntimeSupportTemplate.matchesVariant(Opt.some("v"), "Some"));
        assertTrue(RuntimeSupportTemplate.matchesVariant(Opt.none(), "None"));
        assertTrue(RuntimeSupportTemplate.matchesVariant("ACTIVE", "ACTIVE"));
        assertTrue(RuntimeSupportTemplate.matchesVariant(Map.of("$tag", "Created"), "Created"));
        assertFalse(RuntimeSupportTemplate.matchesVariant(123, "X"));

        assertEquals("v", RuntimeSupportTemplate.extractVariantBinding(Opt.some("v"), null, 0));
        assertEquals("uq_code", RuntimeSupportTemplate.extractVariantBinding(errNamed, "constraint", 0));
        assertEquals("code", RuntimeSupportTemplate.extractVariantBinding(errNamed, null, 1));
        assertEquals("", RuntimeSupportTemplate.extractVariantBinding(errNamed, null, 9));
        assertEquals("val", RuntimeSupportTemplate.extractVariantBinding(Map.of("k", "val"), "k", 0));
        assertEquals("raw", RuntimeSupportTemplate.extractVariantBinding("raw", null, 0));

        // Pure ports + SchemaDescriptor + DB/HTTP/FS/Hash/Ext helpers
        SchemaDescriptor itemSchema = SchemaDescriptor.builder("Item")
                .tableName("items")
                .field(FieldDescriptor.uuid("id", true))
                .field(FieldDescriptor.builder("itemCode", FieldKind.STR).required(true).uniqueConstraint("uq_item_code").build())
                .field(FieldDescriptor.opt("noteOpt", FieldDescriptor.str("noteOpt", false, 0, 50, null)))
                .field(FieldDescriptor.intField("version", false, 1L, 999L))
                .field(FieldDescriptor.dec("amount", true, BigDecimal.ZERO, null))
                .field(FieldDescriptor.bool("activeFlag", false))
                .field(FieldDescriptor.time("createdAt", true))
                .field(FieldDescriptor.enumField("status", true, List.of("DRAFT", "ACTIVE")))
                .build();

        EvidenceVector pure = RuntimeSupportTemplate.createTestPurePorts(
                "", 10L, new SchemaDescriptor[]{itemSchema}, new String[]{"ExtSvc"}, new String[]{"maven:x:y:1"});
        EvidenceVector fixedPure = RuntimeSupportTemplate.createTestPurePorts(
                "2026-11-24T10:00:00Z", 11L, null, new String[0], new String[0]);
        assertNotNull(fixedPure.clock().now());

        // camelToSnake + toDbRow + fromDbRow (snake, lower, camel)
        assertEquals("created_at", RuntimeSupportTemplate.camelToSnake("createdAt"));
        UUID rowId = pure.id().uuid();
        Instant now = pure.clock().now();
        Map<String, Object> dbRow = RuntimeSupportTemplate.toDbRow(Map.of(
                "id", rowId,
                "itemCode", "C-1",
                "version", 1,
                "amount", new BigDecimal("12.50"),
                "activeFlag", true,
                "createdAt", now,
                "status", "DRAFT"
        ), itemSchema);
        assertEquals("C-1", dbRow.get("item_code"));
        assertEquals(Opt.none(), dbRow.get("note_opt"));

        Map<String, Object> projected = RuntimeSupportTemplate.fromDbRow(Map.of(
                "id", rowId.toString(),
                "itemcode", "C-1",
                "note_opt", "hi",
                "version", 1L,
                "amount", "12.50",
                "active_flag", Boolean.TRUE,
                "createdAt", now.toString(),
                "status", "DRAFT"
        ), itemSchema);
        assertEquals(Opt.some("hi"), projected.get("noteOpt"));
        assertEquals(rowId, projected.get("id"));
        assertEquals(1, projected.get("version"));
        assertEquals(dbRow, RuntimeSupportTemplate.fromDbRow(dbRow, null));

        // HTTP bind / reply / empty / fail
        SchemaDescriptor bodySchema = SchemaDescriptor.builder("Body")
                .field(FieldDescriptor.str("code", true, 2, 10, null))
                .build();
        SchemaDescriptor pathIdSchema = SchemaDescriptor.builder("PathId")
                .field(FieldDescriptor.uuid("id", true))
                .build();
        HttpIngress okIng = new HttpIngress("POST", "/items/" + rowId,
                Map.of("id", rowId.toString()), Map.of("code", "AB"), "{\"code\":\"AB\"}", Map.of());
        assertEquals(Opt.none(), RuntimeSupportTemplate.httpBind(pure, null, "body", bodySchema, true).unwrap());
        assertEquals(Opt.none(), RuntimeSupportTemplate.httpBind(
                pure, new HttpIngress("POST", "/", Map.of(), Map.of(), " ", Map.of()), "body", bodySchema, true).unwrap());
        assertTrue(RuntimeSupportTemplate.httpBind(pure, okIng, "body", bodySchema, true).isOk());
        assertTrue(RuntimeSupportTemplate.httpBind(pure, okIng, "body", bodySchema, false).isOk());
        assertTrue(RuntimeSupportTemplate.httpBind(pure, okIng, "path.id", pathIdSchema, false).isOk());
        assertTrue(RuntimeSupportTemplate.httpBind(pure, okIng, "path.id", pathIdSchema, true).isOk());
        assertTrue(RuntimeSupportTemplate.httpBind(pure, okIng, "path", pathIdSchema, false).isOk());
        assertTrue(RuntimeSupportTemplate.httpBind(pure, okIng, "query", bodySchema, false).isOk());

        HttpIngress badJsonIng = new HttpIngress("POST", "/items/bad", Map.of("id", "bad"), Map.of(), "{bad", Map.of());
        assertEquals("BadRequest", RuntimeSupportTemplate.httpBind(pure, badJsonIng, "body", bodySchema, false).unwrapErr().variant());
        HttpIngress invalidIng = new HttpIngress("POST", "/items", Map.of(), Map.of(), "{\"code\":\"X\"}", Map.of());
        assertEquals("Invalid", RuntimeSupportTemplate.httpBind(pure, invalidIng, "body", bodySchema, false).unwrapErr().variant());
        assertEquals("BadRequest", RuntimeSupportTemplate.httpBind(pure, badJsonIng, "path.id", pathIdSchema, false).unwrapErr().variant());

        assertEquals(200, RuntimeSupportTemplate.httpReply(pure, 200, Map.of("ok", true)).status());
        assertEquals("v", RuntimeSupportTemplate.httpReplyHeaders(pure, 200, "b", Map.of("X-H", "v")).headers().get("X-H"));
        assertEquals(204, RuntimeSupportTemplate.httpEmpty(pure, 204).status());
        assertEquals(422, RuntimeSupportTemplate.httpFail3(pure, 422, "V", List.of(new FieldViolation("f", "bad"))).status());
        for (int st : List.of(400, 404, 409, 502, 503, 500)) {
            assertEquals(st, RuntimeSupportTemplate.httpFail3(pure, st, "ERR", null).status());
        }
        assertEquals(400, RuntimeSupportTemplate.httpFail5(pure, 400, "E", "CONTRACT", "m", List.of()).status());

        // DB helpers (tx, insert, get, queryPage, updateOptimistic, deleteById, check/fk normalization)
        Outcome<Object> txOut = RuntimeSupportTemplate.dbTxBegin(pure);
        assertTrue(txOut.isOk());
        Object tx = txOut.unwrap();
        assertTrue(RuntimeSupportTemplate.dbInsert(pure, tx, "items", projected, itemSchema, false).isOk());
        assertTrue(RuntimeSupportTemplate.dbTxCommit(pure, tx).isOk());
        assertTrue(RuntimeSupportTemplate.dbTxCommit(pure, tx).isErr());

        assertTrue(RuntimeSupportTemplate.dbGet(pure, null, "items", rowId, itemSchema).isOk());
        assertEquals("NotFound", RuntimeSupportTemplate.dbGet(pure, null, "items", pure.id().uuid(), itemSchema).unwrapErr().variant());
        assertTrue(RuntimeSupportTemplate.dbQueryPage(pure, "items", Map.of(), null, 0, 10, itemSchema).isOk());
        assertTrue(RuntimeSupportTemplate.dbQueryPage(pure, "items", Map.of(), "id ASC", 0, 10, itemSchema).isOk());
        assertTrue(RuntimeSupportTemplate.dbUpdateOptimistic(pure, null, "items", rowId, 1, Map.of("status", "ACTIVE"), itemSchema, false).isOk());
        assertEquals("Conflict", RuntimeSupportTemplate.dbUpdateOptimistic(pure, null, "items", rowId, 1, Map.of("status", "ACTIVE"), itemSchema, false).unwrapErr().variant());

        MemDbPort memDb = (MemDbPort) pure.db();
        memDb.addCheckConstraint("items", "ck_pos", row -> false);
        Map<String, Object> freshCheckRow = new java.util.LinkedHashMap<>(projected);
        freshCheckRow.put("id", pure.id().uuid());
        freshCheckRow.put("itemCode", "C-CHECK");
        assertEquals("DbIo", RuntimeSupportTemplate.dbInsert(pure, null, "items", freshCheckRow, itemSchema, false).unwrapErr().variant());
        assertEquals("Check", RuntimeSupportTemplate.dbInsert(pure, null, "items", freshCheckRow, itemSchema, true).unwrapErr().variant());

        memDb.injectNextFault(Outcome.err("FkConflict", Map.of("constraint", "fk_x")));
        assertEquals("DbIo", RuntimeSupportTemplate.dbDeleteById(pure, "items", rowId, false).unwrapErr().variant());
        assertTrue(RuntimeSupportTemplate.dbDeleteById(pure, "items", rowId, true).isOk());

        // FS + Hash + Ext + extractCallParam
        assertTrue(RuntimeSupportTemplate.fsWriteAtomic(pure, "ok.txt", "hello").isOk());
        assertTrue(RuntimeSupportTemplate.fsWriteAtomic(pure, "raw.bin", "bytes".getBytes(StandardCharsets.UTF_8)).isOk());
        ((MemFsPort) pure.fs()).setFailAllWrites(true);
        assertEquals("FsIo", RuntimeSupportTemplate.fsWriteAtomic(pure, "fail.txt", "x").unwrapErr().variant());

        assertEquals(64, RuntimeSupportTemplate.hashSha256Hex(pure, "abc").length());
        assertEquals(64, RuntimeSupportTemplate.hashSha256Hex(pure, new byte[]{1, 2}).length());

        assertTrue(RuntimeSupportTemplate.extCall(pure, "ExtSvc", "ping", new Object[]{"a"}, false).isOk());
        assertTrue(RuntimeSupportTemplate.extCall(pure, "ExtSvc", "ping", new Object[0], false).isOk());

        EvidenceVector nullExtPorts = EvidenceVector.builder()
                .http(new MemHttpPort(pure.clock()))
                .db(memDb)
                .fs(new MemFsPort())
                .clock(pure.clock())
                .id(pure.id())
                .hash(JvmSha256Port.INSTANCE)
                .ext("NullSvc", ExtPortAdapter.builder("ext:null")
                        .op("getNull", args -> null)
                        .op("boom", args -> { throw new IllegalStateException("fail"); })
                        .build())
                .build();
        assertEquals(Opt.none(), RuntimeSupportTemplate.extCall(nullExtPorts, "NullSvc", "getNull", new Object[0], true).unwrap());
        assertEquals("ExtErr", RuntimeSupportTemplate.extCall(nullExtPorts, "NullSvc", "getNull", new Object[0], false).unwrapErr().variant());
        assertEquals("ExtErr", RuntimeSupportTemplate.extCall(nullExtPorts, "NullSvc", "boom", new Object[0], false).unwrapErr().variant());

        assertEquals("v", RuntimeSupportTemplate.extractCallParam(Map.of("k", "v"), "k", 0));
        assertEquals("b", RuntimeSupportTemplate.extractCallParam(new Object[]{"a", "b"}, "x", 1));
        assertEquals("a", RuntimeSupportTemplate.extractCallParam(List.of("a"), "x", 0));
        assertEquals("solo", RuntimeSupportTemplate.extractCallParam("solo", "x", 0));
        assertEquals(null, RuntimeSupportTemplate.extractCallParam("solo", "x", 1));

        // createProdPorts smoke + clean close
        EvidenceVector prod = RuntimeSupportTemplate.createProdPorts("", new String[]{"ExtSvc"}, new String[]{"maven:a:b:1"});
        try {
            assertNotNull(prod.db());
        } finally {
            if (prod.db() instanceof AutoCloseable ac) {
                ac.close();
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void deterministicSimulationTestingReproducesSeededFaultsIdentically() throws Exception {
        String minimalSrc = readResource("/fixtures/valid/minimal_service.ros");
        CompiledJvmUnit unit = compiler.compileToJvm("minimal_service.ros", minimalSrc);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        long seed = 0x5EED_CAFE_BEEFL;
        List<String> run1 = runSeededDstSimulation(seed, unit, artifacts);
        List<String> run2 = runSeededDstSimulation(seed, unit, artifacts);
        assertEquals(run1, run2, "DST runs with identical 64-bit seed must be 100% deterministic");
        assertTrue(run1.stream().anyMatch(s -> s.startsWith("FAULT:")),
                "Seeded DST simulation must inject and deterministically capture faults");
    }

    private List<String> runSeededDstSimulation(
            long seed,
            CompiledJvmUnit unit,
            Map<String, ArtifactInvoker> artifacts
    ) {
        FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-24T12:00:00Z"));
        MemDbPort db = new MemDbPort();
        db.addUniqueConstraint("items", "code", "uq_items_code");
        db.configureSeededFaults(seed, 0.30);
        MemFsPort fs = new MemFsPort();
        SplittableRandom rng = new SplittableRandom(seed);
        EvidenceVector ports = EvidenceVector.builder()
                .http(new MemHttpPort(clock))
                .db(db)
                .fs(fs)
                .clock(clock)
                .id(new SeqUuidPort(seed))
                .hash(JvmSha256Port.INSTANCE)
                .ext("RenderLib", ExtPortAdapter.builder("maven:org.example:item-render:1.0.0")
                        .op("serializeItem", args -> "{\"ok\":true}")
                        .build())
                .build();

        List<String> events = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
            EvidenceVector traced = TracingPorts.wrap(ports, trace);
            String code = "DST-" + (i % 4);
            HttpIngress ing = new HttpIngress("POST", "/items", Map.of(), Map.of(),
                    "{\"code\":\"" + code + "\",\"title\":\"Item " + i + "\",\"amount\":" + (10 + rng.nextInt(50))
                            + ",\"ownerEmail\":\"dst@example.org\"}", Map.of());
            HttpOut out = (HttpOut) artifacts.get("Item.Create").invoke(traced, trace, ing);
            if (out.status() >= 500) {
                ReplayCapsule cap = ReplayCapsuleRecorder.recordFault(
                        "Item.Create", unit.dagIndex().artifact("Item.Create").artifactHash(),
                        seed, ing, trace, unit.dagIndex(), null);
                ReplayRunner.ReplayResult rr = ReplayRunner.replay(artifacts.get("Item.Create"), cap, unit.dagIndex());
                events.add("FAULT:" + out.status() + ":" + cap.capsuleId() + ":" + rr.diagnostic().code());
            } else {
                events.add("OK:" + out.status() + ":" + code);
            }
        }
        return events;
    }

    @Test
    @SuppressWarnings("unchecked")
    void exportsLiveDiagnosticEnvelopesAndVerifiesAll8KeysAndSingleLineJson(@TempDir Path tempDir) throws Exception {
        List<String> exportedJsonLines = new ArrayList<>();

        // 1. All 5 compile-time UnifiedDiagnosticEnvelopes from fixtures/invalid/*.ros
        for (String fixture : List.of(
                "dag_cycle.ros",
                "unhandled_error.ros",
                "undeclared_port.ros",
                "url_pii_leak.ros",
                "static_refinement_fail.ros"
        )) {
            String src = readResource("/fixtures/invalid/" + fixture);
            RosettaCompileException ex = assertThrows(
                    RosettaCompileException.class,
                    () -> compiler.check(fixture, src)
            );
            exportedJsonLines.add(ex.primaryDiagnostic().toJsonLine());
        }

        // 2. Live runtime FLT-1 (DB_CONSTRAINT) & FLT-2 (FS_IO) from compiled JVM bytecode
        String minimalSrc = readResource("/fixtures/valid/minimal_service.ros");
        CompiledJvmUnit unit = compiler.compileToJvm("minimal_service.ros", minimalSrc);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        Path exportDir = tempDir.resolve("exports");
        String h2Url = "jdbc:h2:mem:live_env_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        List<String> sinkLines = new CopyOnWriteArrayList<>();

        try (JdbcDbPort jdbcDb = JdbcDbPort.create(h2Url, "sa", "", unit.ddlSql())) {
            try (Connection c = jdbcDb.dataSource().getConnection(); Statement st = c.createStatement()) {
                st.execute("ALTER TABLE items ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> 'FORBIDDEN')");
            }
            EvidenceVector prodPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort(new FixedClockPort(Instant.parse("2026-11-24T12:00:00Z"))))
                    .db(jdbcDb)
                    .fs(new NioFsPort(exportDir))
                    .clock(new FixedClockPort(Instant.parse("2026-11-24T12:00:00Z")))
                    .id(IdPort.random())
                    .hash(HashPort.sha256())
                    .ext("RenderLib", ExtPortAdapter.builder("maven:org.example:item-render:1.0.0")
                            .op("serializeItem", args -> "{\"ok\":true}")
                            .build())
                    .build();

            try (LoomHttpServer server = LoomHttpServer.builder(prodPorts)
                    .port(0)
                    .dagIndex(unit.dagIndex())
                    .diagnosticSink(sinkLines::add)
                    .route("POST", "/items", "Item.Create",
                            unit.dagIndex().artifact("Item.Create").artifactHash(), artifacts.get("Item.Create"))
                    .route("PUT", "/items/{id}", "Item.Update",
                            unit.dagIndex().artifact("Item.Update").artifactHash(), artifacts.get("Item.Update"))
                    .route("POST", "/items/{id}/export", "Item.Export",
                            unit.dagIndex().artifact("Item.Export").artifactHash(), artifacts.get("Item.Export"))
                    .build()
                    .start()) {
                HttpClient client = HttpClient.newHttpClient();
                String baseUrl = "http://127.0.0.1:" + server.boundPort();

                // FLT-1: DB CHECK violation
                HttpResponse<String> flt1Resp = sendJson(client, baseUrl + "/items", "POST",
                        "{\"code\":\"FLT1-1\",\"title\":\"FORBIDDEN\",\"amount\":20.0,\"ownerEmail\":\"a@b.it\"}");
                assertEquals(500, flt1Resp.statusCode());

                // Create valid ACTIVE item and trigger FLT-2: FS directory obstacle
                HttpResponse<String> created = sendJson(client, baseUrl + "/items", "POST",
                        "{\"code\":\"FLT2-1\",\"title\":\"Valid Item\",\"amount\":20.0,\"ownerEmail\":\"a@b.it\"}");
                assertEquals(201, created.statusCode());
                String itemId = String.valueOf(StrictJsonCodec.readMap(created.body()).get("id"));

                HttpResponse<String> updated = sendJson(client, baseUrl + "/items/" + itemId, "PUT",
                        "{\"title\":\"Valid Active\",\"amount\":25.0,\"status\":\"ACTIVE\",\"expectedVersion\":1}");
                assertEquals(200, updated.statusCode());

                Path obstacle = exportDir.resolve("item-FLT2-1.csv");
                Files.createDirectories(obstacle);
                Files.writeString(obstacle.resolve("lock.txt"), "x", StandardCharsets.UTF_8);

                HttpResponse<String> flt2Resp = sendJson(client, baseUrl + "/items/" + itemId + "/export", "POST",
                        "{\"format\":\"CSV\"}");
                assertEquals(503, flt2Resp.statusCode());
            }
        }

        assertEquals(2, sinkLines.size());
        exportedJsonLines.addAll(sinkLines);
        assertEquals(7, exportedJsonLines.size());

        Path outFile = resolveRepoRoot().resolve("bench-out").resolve("m2-live-envelopes.jsonl");
        Files.createDirectories(outFile.getParent());
        Files.writeString(outFile, String.join("\n", exportedJsonLines) + "\n", StandardCharsets.UTF_8);

        List<String> requiredKeys = List.of("stage", "code", "origin", "cause", "slice", "expect", "cap", "fix");
        for (String line : exportedJsonLines) {
            assertFalse(line.contains("\n") || line.contains("\r"), "Envelope must be single-line JSON: " + line);
            JsonNode tree = StrictJsonCodec.readTree(line);
            assertEquals(8, tree.size(), "Envelope must have exactly 8 keys: " + line);
            for (String key : requiredKeys) {
                assertTrue(tree.has(key), "Missing key " + key + " in: " + line);
            }
            assertFalse(line.contains("java.lang.") || line.contains("org.springframework."), "No framework noise: " + line);
        }
        assertEquals("DB_CONSTRAINT", UnifiedDiagnosticEnvelope.fromJson(exportedJsonLines.get(5)).code());
        assertEquals("FS_IO", UnifiedDiagnosticEnvelope.fromJson(exportedJsonLines.get(6)).code());
    }

    private static HttpResponse<String> sendJson(
            HttpClient client,
            String url,
            String method,
            String body
    ) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public static final class SampleBridgeLib {
        public byte[] renderPdf(String title, BigDecimal total) {
            return (title + ":" + total).getBytes(StandardCharsets.UTF_8);
        }

        public String findWatermark(int id) {
            return id == 0 ? "" : "WM-" + id;
        }
    }
}
