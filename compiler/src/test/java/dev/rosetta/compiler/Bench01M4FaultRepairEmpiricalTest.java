package dev.rosetta.compiler;

import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayCapsuleRecorder;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.ReplayRunner.ReplayResult;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.TracingPorts;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.fs.NioFsPort;
import dev.rosetta.runtime.port.http.ApiErrorResponse;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.JvmSha256Port;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Empirical Milestone M4 fault-repair verification suite exercising the exact NDJSON patches
 * produced in the blind {@code gemini-3.8-flash-medium} trial across {@code FLT-1}, {@code FLT-2},
 * and {@code FLT-3}, verifying {@code R_fault = 1} and {@code < 5 ms} {@link ReplayRunner} verification.
 */
class Bench01M4FaultRepairEmpiricalTest {

    private static final String BLIND_FLT1_PATCH =
            "{\"op\":\"wire_error\",\"artifact\":\"Record.Create\",\"node\":\"saved\",\"pattern\":\"Check(constraint)\",\"handler\":\"Http.fail(422, \\\"CHECK_CONSTRAINT_VIOLATION\\\", \\\"DB_CONSTRAINT\\\", \\\"Database check constraint violated\\\", [])\"}";

    private static final String BLIND_FLT2_PATCH =
            "{\"op\":\"wire_error\",\"artifact\":\"Record.Export\",\"node\":\"bytesWritten\",\"pattern\":\"FsIo(errno, msg)\",\"handler\":\"Http.fail(503, \\\"EXPORT_IO_FAILURE\\\", \\\"FS_IO\\\", \\\"Failed exporting record file\\\", [])\"}";

    private static final String BLIND_FLT3_PATCH = String.join("\n",
            "{\"op\":\"replace_node\",\"artifact\":\"Record.List\",\"node\":\"pageOut\",\"expr\":\"Db.queryPage[Record](\\\"records\\\", {status: q.status}, \\\"created_at DESC, id ASC\\\", q.page, q.size)\"}",
            "{\"op\":\"replace_node\",\"artifact\":\"Record.Update\",\"node\":\"upd\",\"expr\":\"Db.updateOptimistic[Record](tx, \\\"records\\\", id, body.expectedVersion, {title: body.title, amount: body.amount, currency: body.currency, status: body.status, updatedAt: now})\"}"
    );

    private final RosettaCompiler compiler = new RosettaCompiler();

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

    private static String loadM4Source() throws Exception {
        Path p = resolveRepoRoot().resolve("examples").resolve("bench-01-rosetta-m4").resolve("src").resolve("bench01.ros");
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    @Test
    void blindFlt1RepairConvergesInOneTurnAndVerifiesAgainstReplayCapsuleUnderFiveMs() throws Exception {
        String baseM4 = loadM4Source();
        CompiledJvmUnit buggyUnit = compiler.compileToJvm("flt1_buggy.ros", baseM4);
        ClassLoader buggyCl = buggyUnit.createInMemoryClassLoader(getClass().getClassLoader());
        ArtifactInvoker buggyCreate = (ArtifactInvoker) buggyCl
                .loadClass(buggyUnit.artifactClassBinaryNames().get("Record.Create"))
                .getField("INSTANCE").get(null);

        String dbUrl = "jdbc:h2:mem:m4_flt1_repair_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (JdbcDbPort jdbc = JdbcDbPort.create(dbUrl, "sa", "", buggyUnit.ddlSql())) {
            try (Connection conn = jdbc.dataSource().getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> '__FLT1_TRIGGER__')");
            }

            ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
            FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-26T12:00:00Z"));
            EvidenceVector ports = TracingPorts.wrap(EvidenceVector.builder()
                    .http(new StandardHttpPort("/records", clock))
                    .db(jdbc)
                    .clock(clock)
                    .id(new SeqUuidPort(1L))
                    .hash(JvmSha256Port.INSTANCE)
                    .build(), trace);

            HttpIngress ingress = HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                    "{\"code\":\"FLT1B-REPAIR\",\"title\":\"__FLT1_TRIGGER__\",\"amount\":20.0,\"currency\":\"EUR\"}");
            HttpOut faultOut = (HttpOut) buggyCreate.invoke(ports, trace, ingress);
            assertEquals(500, faultOut.status());

            ReplayCapsule capsule = ReplayCapsuleRecorder.recordFault(
                    "Record.Create", "h:flt1", 0L, ingress, trace, buggyUnit.dagIndex(), PrivacyScrubber.defaultInstance());
            assertEquals("DB_CONSTRAINT", capsule.expectedDiagnostic().code());
            assertEquals(List.of("wire_error", "saved", "Check"), capsule.expectedDiagnostic().fix());

            // Apply blind flash NDJSON patch (R_fault = 1)
            PatchResult repaired = compiler.patchAndCheck(baseM4, BLIND_FLT1_PATCH);
            CompiledJvmUnit fixedUnit = compiler.compileToJvm("flt1_fixed.ros", repaired.canonicalSource());
            ClassLoader fixedCl = fixedUnit.createInMemoryClassLoader(getClass().getClassLoader());
            ArtifactInvoker fixedCreate = (ArtifactInvoker) fixedCl
                    .loadClass(fixedUnit.artifactClassBinaryNames().get("Record.Create"))
                    .getField("INSTANCE").get(null);

            // Warmup & measure ReplayCapsule verification of the fix without DB or HTTP server
            ReplayRunner.replay(fixedCreate, capsule, fixedUnit.dagIndex());
            ReplayResult replayRes = ReplayRunner.replay(fixedCreate, capsule, fixedUnit.dagIndex());
            assertNull(replayRes.diagnostic(), "Expected 422 handled outcome with zero unhandled diagnostic");
            HttpOut fixedOut = (HttpOut) replayRes.output();
            assertEquals(422, fixedOut.status());
            ApiErrorResponse errBody = (ApiErrorResponse) fixedOut.body();
            assertEquals("CHECK_CONSTRAINT_VIOLATION", errBody.code());
            assertEquals("DB_CONSTRAINT", errBody.category());
            assertTrue(replayRes.durationMillis() < 5.0,
                    "FLT-1 capsule verification exceeded 5 ms: " + replayRes.durationMillis());
            System.out.printf(Locale.ROOT, "[M4-REPAIR-FLT1] R_fault=1 replay_verify_ms=%.3f%n", replayRes.durationMillis());
        }
    }

    @Test
    void blindFlt2RepairConvergesInOneTurnAndVerifiesAgainstReplayCapsuleUnderFiveMs(@TempDir Path tempDir) throws Exception {
        String baseM4 = loadM4Source();
        // Seed FLT-2 defect: FsIo misrouted to 500 INTERNAL_ERROR
        PatchResult seededBug = compiler.patchAndCheck(baseM4,
                "{\"op\":\"wire_error\",\"artifact\":\"Record.Export\",\"node\":\"bytesWritten\",\"pattern\":\"FsIo(errno, msg)\",\"handler\":\"Http.fail(500, \\\"INTERNAL_ERROR\\\", \\\"INTERNAL\\\", \\\"Unexpected error\\\", [])\"}");
        CompiledJvmUnit buggyUnit = compiler.compileToJvm("flt2_buggy.ros", seededBug.canonicalSource());
        ClassLoader buggyCl = buggyUnit.createInMemoryClassLoader(getClass().getClassLoader());
        ArtifactInvoker buggyCreate = (ArtifactInvoker) buggyCl
                .loadClass(buggyUnit.artifactClassBinaryNames().get("Record.Create")).getField("INSTANCE").get(null);
        ArtifactInvoker buggyExport = (ArtifactInvoker) buggyCl
                .loadClass(buggyUnit.artifactClassBinaryNames().get("Record.Export")).getField("INSTANCE").get(null);

        String dbUrl = "jdbc:h2:mem:m4_flt2_repair_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Path exportDir = tempDir.resolve("exports");
        Files.createDirectories(exportDir);

        try (JdbcDbPort jdbc = JdbcDbPort.create(dbUrl, "sa", "", buggyUnit.ddlSql())) {
            FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-26T12:00:00Z"));
            NioFsPort nioFs = new NioFsPort(exportDir);
            EvidenceVector seedPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort("/records", clock))
                    .db(jdbc)
                    .fs(nioFs)
                    .clock(clock)
                    .id(new SeqUuidPort(1L))
                    .hash(JvmSha256Port.INSTANCE)
                    .build();

            HttpOut created = (HttpOut) buggyCreate.invoke(seedPorts, new ExecutionTraceBuffer(),
                    HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                            "{\"code\":\"FLT2-REP\",\"title\":\"Export Repair\",\"amount\":55.0,\"currency\":\"EUR\"}"));
            assertEquals(201, created.status());
            UUID id = Values.asUuid(Values.asMap(created.body()).get("id"));

            // Create blocking non-empty directory obstacle
            Path blockerDir = exportDir.resolve("record-" + id + ".json");
            Files.createDirectories(blockerDir);
            Files.writeString(blockerDir.resolve("blocker.txt"), "obstacle");

            ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
            EvidenceVector tracedPorts = TracingPorts.wrap(
                    seedPorts.withHttp(new StandardHttpPort("/records/" + id + "/export", clock)), trace);
            HttpIngress expIngress = HttpIngress.of("POST", "/records/" + id + "/export",
                    Map.of("id", id.toString()), Map.of(), "{\"format\":\"JSON\"}");

            HttpOut buggyOut = (HttpOut) buggyExport.invoke(tracedPorts, trace, expIngress);
            assertEquals(500, buggyOut.status());

            ReplayCapsule capsule = ReplayCapsuleRecorder.recordFault(
                    "Record.Export", "h:flt2", 0L, expIngress, trace, buggyUnit.dagIndex(), PrivacyScrubber.defaultInstance());
            assertEquals("FS_IO", capsule.expectedDiagnostic().code());

            // Apply blind flash NDJSON patch (R_fault = 1)
            PatchResult repaired = compiler.patchAndCheck(seededBug.canonicalSource(), BLIND_FLT2_PATCH);
            assertEquals(baseM4, repaired.canonicalSource());
            CompiledJvmUnit fixedUnit = compiler.compileToJvm("flt2_fixed.ros", repaired.canonicalSource());
            ClassLoader fixedCl = fixedUnit.createInMemoryClassLoader(getClass().getClassLoader());
            ArtifactInvoker fixedExport = (ArtifactInvoker) fixedCl
                    .loadClass(fixedUnit.artifactClassBinaryNames().get("Record.Export")).getField("INSTANCE").get(null);

            ReplayRunner.replay(fixedExport, capsule, fixedUnit.dagIndex());
            ReplayResult replayRes = ReplayRunner.replay(fixedExport, capsule, fixedUnit.dagIndex());
            HttpOut fixedOut = (HttpOut) replayRes.output();
            assertEquals(503, fixedOut.status());
            ApiErrorResponse errBody = (ApiErrorResponse) fixedOut.body();
            assertEquals("EXPORT_IO_FAILURE", errBody.code());
            assertEquals("FS_IO", errBody.category());
            assertTrue(replayRes.durationMillis() < 5.0,
                    "FLT-2 capsule verification exceeded 5 ms: " + replayRes.durationMillis());
            System.out.printf(Locale.ROOT, "[M4-REPAIR-FLT2] R_fault=1 replay_verify_ms=%.3f%n", replayRes.durationMillis());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void blindFlt3RepairConvergesInOneTurnAndVerifiesViaPureEffectSuiteInMilliseconds() throws Exception {
        String baseM4 = loadM4Source();
        // Seed FLT-3 logic regressions: ASC sort + cur.version bypassing expectedVersion
        String seedFlt3Bug = String.join("\n",
                "{\"op\":\"replace_node\",\"artifact\":\"Record.List\",\"node\":\"pageOut\",\"expr\":\"Db.queryPage[Record](\\\"records\\\", {status: q.status}, \\\"created_at ASC, id ASC\\\", q.page, q.size)\"}",
                "{\"op\":\"replace_node\",\"artifact\":\"Record.Update\",\"node\":\"upd\",\"expr\":\"Db.updateOptimistic[Record](tx, \\\"records\\\", id, cur.version, {title: body.title, amount: body.amount, currency: body.currency, status: body.status, updatedAt: now})\"}"
        );
        PatchResult buggySrc = compiler.patchAndCheck(baseM4, seedFlt3Bug);

        // Apply blind flash NDJSON patch (R_fault = 1)
        PatchResult repaired = compiler.patchAndCheck(buggySrc.canonicalSource(), BLIND_FLT3_PATCH);
        assertEquals(baseM4, repaired.canonicalSource());

        CompiledJvmUnit fixedUnit = compiler.compileToJvm("flt3_fixed.ros", repaired.canonicalSource());
        ClassLoader cl = fixedUnit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(fixedUnit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        long t0 = System.nanoTime();
        EvidenceVector purePorts = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        FixedClockPort clock = (FixedClockPort) purePorts.clock();

        HttpOut r1 = (HttpOut) artifacts.get("Record.Create").invoke(purePorts, new ExecutionTraceBuffer(),
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"R-1\",\"title\":\"Older\",\"amount\":10,\"currency\":\"EUR\"}"));
        UUID id1 = Values.asUuid(Values.asMap(r1.body()).get("id"));
        clock.advance(Duration.ofSeconds(5));
        HttpOut r2 = (HttpOut) artifacts.get("Record.Create").invoke(purePorts, new ExecutionTraceBuffer(),
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"R-2\",\"title\":\"Newer\",\"amount\":20,\"currency\":\"USD\"}"));
        UUID id2 = Values.asUuid(Values.asMap(r2.body()).get("id"));

        // Verify DESC order
        HttpOut listed = (HttpOut) artifacts.get("Record.List").invoke(purePorts, new ExecutionTraceBuffer(),
                HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "0", "size", "10"), ""));
        PageResult<Map<String, Object>> page = (PageResult<Map<String, Object>>) listed.body();
        assertEquals(List.of(id2, id1), page.items().stream().map(m -> Values.asUuid(m.get("id"))).toList());

        // Advance id1 to v2, then verify stale expectedVersion=1 -> 409 OPTIMISTIC_LOCK_CONFLICT
        HttpOut u1 = (HttpOut) artifacts.get("Record.Update").invoke(purePorts, new ExecutionTraceBuffer(),
                HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                        "{\"title\":\"V2\",\"amount\":15,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":1}"));
        assertEquals(200, u1.status());

        HttpOut stale = (HttpOut) artifacts.get("Record.Update").invoke(purePorts, new ExecutionTraceBuffer(),
                HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                        "{\"title\":\"Stale\",\"amount\":99,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":1}"));
        assertEquals(409, stale.status());
        assertNotNull(stale.body());
        assertEquals("OPTIMISTIC_LOCK_CONFLICT", ((ApiErrorResponse) stale.body()).code());

        double verifyMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(verifyMs < 1000.0, "Pure FLT-3 verification exceeded budget: " + verifyMs);
        System.out.printf(Locale.ROOT, "[M4-REPAIR-FLT3] R_fault=1 pure_verify_ms=%.3f%n", verifyMs);
    }
}
