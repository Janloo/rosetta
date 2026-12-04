package dev.rosetta.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.jvm.RuntimeSupportTemplate;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.patch.NodePatchEngine;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.compiler.syntax.GbnfGrammar;
import dev.rosetta.compiler.syntax.RosettaParser;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.DagIndex;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayCapsuleRecorder;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.ReplayRunner.ReplayResult;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.TracingPorts;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.fs.NioFsPort;
import dev.rosetta.runtime.port.http.ApiErrorResponse;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Milestone M4 automated verification suite covering atomic NDJSON patches ({@code MNT-1..3}),
 * built-in {@code Codec} / {@code Hash} / {@code SqlDdlSynthesizer}, pure-effect execution {@code < 1s},
 * {@code CapabilityBytecodeVerifier}, {@code java -Xverify:all}, live H2/NIO/Loom fault parity,
 * and GDPR-safe {@link ReplayCapsuleRecorder} slice compaction.
 */
class Bench01RosettaM4VerificationTest {

    private static final Set<String> EXPECTED_ARTIFACTS = Set.of(
            "Health.Check",
            "Record.Create",
            "Record.List",
            "Record.Get",
            "Record.Update",
            "Record.Delete",
            "Record.Export"
    );

    private static final List<String> ENVELOPE_KEYS = List.of(
            "stage", "code", "origin", "cause", "slice", "expect", "cap", "fix"
    );

    private static final String EXPECTED_CSV_HEADER =
            "id,code,title,amount,currency,status,version,createdAt,updatedAt,exportedAt";

    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    private static final Pattern LEAK_PATTERN = Pattern.compile(
            "(?i)(\\bat\\s+[A-Za-z0-9_.$]+\\([^)]*:\\d+\\)|"
                    + "\\b(?:java\\.lang|java\\.sql|org\\.h2|com\\.zaxxer|org\\.springframework)\\.|"
                    + "\\b(?:SQLException|JdbcSQL[A-Za-z]*Exception|DirectoryNotEmptyException|NullPointerException|RuntimeException|StackTrace)\\b|"
                    + "\\bck_flt1_forbidden_title\\b|"
                    + "\\b(?:SELECT|INSERT\\s+INTO|UPDATE\\s+\\w+\\s+SET|DELETE\\s+FROM|ALTER\\s+TABLE)\\b|"
                    + "\"causal_slice\"|\"replay_capsule\"|\"stage\":)"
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

    private static Path m3SourcePath() {
        Path p = resolveRepoRoot().resolve("examples").resolve("bench-01-rosetta").resolve("src").resolve("bench01.ros");
        assertTrue(Files.isRegularFile(p), "Expected M3 bench01.ros source: " + p);
        return p;
    }

    private static Path m4Dir() {
        return resolveRepoRoot().resolve("examples").resolve("bench-01-rosetta-m4");
    }

    private static Path m4SourcePath() {
        Path p = m4Dir().resolve("src").resolve("bench01.ros");
        assertTrue(Files.isRegularFile(p), "Expected M4 bench01.ros source: " + p);
        return p;
    }

    private static Path m4PatchPath(String name) {
        Path p = m4Dir().resolve("patches").resolve(name);
        assertTrue(Files.isRegularFile(p), "Expected M4 patch file: " + p);
        return p;
    }

    private static String loadM4Source() throws IOException {
        return Files.readString(m4SourcePath(), StandardCharsets.UTF_8);
    }

    private static String resolveJdkTool(String toolBaseName) {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve(toolBaseName + ".exe");
        if (Files.exists(exe)) {
            return exe.toAbsolutePath().toString();
        }
        return bin.resolve(toolBaseName).toAbsolutePath().toString();
    }

    @Test
    void stepByStepNdjsonPatchesReproduceM4SourceAndCoverAllNewPatchOps() throws IOException {
        String m3Source = Files.readString(m3SourcePath(), StandardCharsets.UTF_8);
        String mnt1 = Files.readString(m4PatchPath("mnt-1-currency.ndjson"), StandardCharsets.UTF_8);
        String mnt2 = Files.readString(m4PatchPath("mnt-2-archived-guard.ndjson"), StandardCharsets.UTF_8);
        String mnt3 = Files.readString(m4PatchPath("mnt-3-csv-sha256.ndjson"), StandardCharsets.UTF_8);

        PatchResult afterMnt1 = compiler.patchAndCheck(m3Source, mnt1);
        assertEquals(6, afterMnt1.appliedOps());
        assertTrue(afterMnt1.canonicalSource().contains("schema Currency = enum[EUR, USD, GBP]"));
        assertTrue(afterMnt1.canonicalSource().contains("currency: Currency"));
        assertTrue(afterMnt1.canonicalSource().contains("schema CreateRecordReq = pick[Record, code, title, amount, currency]"));
        assertNotNull(compiler.compileToJvm("after_mnt1.ros", afterMnt1.canonicalSource()));

        PatchResult afterMnt2 = compiler.patchAndCheck(afterMnt1.canonicalSource(), mnt2);
        assertEquals(4, afterMnt2.appliedOps());
        assertTrue(afterMnt2.canonicalSource().contains("cur = Db.get[Record](tx, \"records\", id)"));
        assertTrue(afterMnt2.canonicalSource().contains("notArchived = guard cur.status != ARCHIVED else ArchivedImmutable"));
        assertTrue(afterMnt2.canonicalSource().contains("ARCHIVED_RECORD_IMMUTABLE"));
        assertNotNull(compiler.compileToJvm("after_mnt2.ros", afterMnt2.canonicalSource()));

        PatchResult afterMnt3 = compiler.patchAndCheck(afterMnt2.canonicalSource(), mnt3);
        assertEquals(8, afterMnt3.appliedOps());
        assertTrue(afterMnt3.canonicalSource().contains("schema ExportFormat = enum[JSON, CSV]"));
        assertTrue(afterMnt3.canonicalSource().contains("checksumSha256: str(64..64, ~\"^[0-9a-f]{64}$\")"));
        assertTrue(afterMnt3.canonicalSource().contains("artifact Record.Export [Http, Db, Fs, Clock, Codec, Hash] -> HttpOut"));

        String m4OnDisk = loadM4Source();
        assertEquals(-1, m4OnDisk.indexOf('\r'), "M4 bench01.ros must use LF-only line endings");
        assertEquals(m4OnDisk, afterMnt3.canonicalSource(),
                "Sequential NDJSON patches MNT-1..3 must match examples/bench-01-rosetta-m4/src/bench01.ros byte-for-byte");
        assertEquals(m4OnDisk, compiler.format(m4OnDisk),
                "M4 bench01.ros must be in exact canonical normal form");

        // Validate GBNF grammar remains intact and M4 module DDL has VARCHAR(3) & VARCHAR(16) enum sizing
        GbnfGrammar gbnf = GbnfGrammar.loadDefault();
        assertTrue(gbnf.hasRule("root"));
        assertTrue(gbnf.hasRule("match-arm"));
        assertTrue(gbnf.hasRule("node-rhs"));
        ModuleAst parsed = RosettaParser.parse("bench01_m4.ros", m4OnDisk);
        assertEquals(10, parsed.schemas().size());
        assertEquals(7, parsed.artifacts().size());

        CompiledJvmUnit m4Unit = compiler.compileToJvm("bench01_m4.ros", m4OnDisk);
        assertTrue(m4Unit.ddlSql().contains("\"currency\" VARCHAR(3) NOT NULL"), "Expected VARCHAR(3) for Currency:\n" + m4Unit.ddlSql());
        assertTrue(m4Unit.ddlSql().contains("\"status\" VARCHAR(16) NOT NULL"), "Expected VARCHAR(16) for RecordStatus:\n" + m4Unit.ddlSql());
        assertTrue(m4Unit.ddlSql().contains("CONSTRAINT \"ck_records_currency\" CHECK (\"currency\" IN ('EUR', 'USD', 'GBP'))"));

        // Verify all new NodePatchEngine ops in isolation (alias/block upsert_schema, update_artifact_caps, replace_emit)
        String customPatches = """
                {"op":"upsert_schema","schema":"AuditMeta","before":"HealthRes","fields":[{"name":"actor","type":"str(1..64)","annotations":["@pii"]},{"name":"retries","type":"int(>=0)","default":"0"}]}
                {"op":"upsert_schema","schema":"AuditMeta","annotations":["@linear"],"fields":[{"name":"actor","type":"str(1..80)"},{"name":"traceId","type":"uuid"}]}
                {"op":"upsert_schema","schema":"TagList","after":"AuditMeta","type":"list[str]"}
                {"op":"update_artifact_caps","artifact":"Health.Check","add":["Clock","Clock","Codec"],"remove":[]}
                {"op":"update_artifact_caps","artifact":"Health.Check","add":[],"remove":["Codec"]}
                {"op":"replace_emit","artifact":"Health.Check","expr":"Http.reply(200, {status: \\"UP\\"})"}
                """;
        PatchResult customRes = NodePatchEngine.applyNdjson(m4OnDisk, customPatches);
        assertEquals(6, customRes.appliedOps());
        assertTrue(customRes.canonicalSource().contains("@linear\nschema AuditMeta {\n  actor: str(1..80),\n  traceId: uuid\n}"));
        assertTrue(customRes.canonicalSource().contains("schema TagList = list[str]"));
        assertTrue(customRes.canonicalSource().contains("artifact Health.Check [Http, Clock] -> HttpOut"));
        compiler.check("custom_patched.ros", customRes.canonicalSource());

        // Error cases for new ops
        assertThrows(RosettaCompileException.class, () -> NodePatchEngine.applyNdjson(m4OnDisk,
                "{\"op\":\"upsert_schema\",\"schema\":\"X\",\"type\":\"str\",\"before\":\"Record\",\"after\":\"HealthRes\"}"));
        assertThrows(RosettaCompileException.class, () -> NodePatchEngine.applyNdjson(m4OnDisk,
                "{\"op\":\"upsert_schema\",\"schema\":\"X\",\"type\":\"str\",\"after\":\"MissingSchema\"}"));
        assertThrows(RosettaCompileException.class, () -> NodePatchEngine.applyNdjson(m4OnDisk,
                "{\"op\":\"upsert_schema\",\"schema\":\"Dup\",\"fields\":[{\"name\":\"a\",\"type\":\"int\"},{\"name\":\"a\",\"type\":\"str\"}]}"));
        assertThrows(RosettaCompileException.class, () -> NodePatchEngine.applyNdjson(m4OnDisk,
                "{\"op\":\"update_artifact_caps\",\"artifact\":\"Health.Check\",\"add\":\"Clock\"}"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pureEffectTestPureSuiteVerifiesMnt1Mnt2Mnt3UnderOneSecond() throws Exception {
        String source = loadM4Source();
        CompiledJvmUnit unit = compiler.compileToJvm("bench01_m4.ros", source);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        assertEquals(EXPECTED_ARTIFACTS, artifacts.keySet());

        // Cold pass
        long coldStartNs = System.nanoTime();
        runFullM4PureEffectSuite(mainCls, artifacts);
        double coldMs = (System.nanoTime() - coldStartNs) / 1_000_000.0;

        // Warmup passes
        runFullM4PureEffectSuite(mainCls, artifacts);
        runFullM4PureEffectSuite(mainCls, artifacts);

        // Warm pass
        long warmStartNs = System.nanoTime();
        runFullM4PureEffectSuite(mainCls, artifacts);
        double warmMs = (System.nanoTime() - warmStartNs) / 1_000_000.0;

        System.out.printf(Locale.ROOT,
                "[M4-PURE] cold_ms=%.3f warm_ms=%.3f artifacts=%d%n",
                coldMs, warmMs, artifacts.size());

        assertTrue(coldMs < 1000.0, "Cold M4 TestPure suite exceeded 1000 ms budget: " + coldMs + " ms");
        assertTrue(warmMs < 1000.0, "Warm M4 TestPure suite exceeded 1000 ms budget: " + warmMs + " ms");
    }

    @SuppressWarnings("unchecked")
    private static void runFullM4PureEffectSuite(
            Class<?> mainCls,
            Map<String, ArtifactInvoker> artifacts
    ) throws Exception {
        EvidenceVector purePorts = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        MemFsPort memFs = (MemFsPort) purePorts.fs();
        FixedClockPort clock = (FixedClockPort) purePorts.clock();

        // 1. Health.Check
        HttpOut health = invokePure(artifacts, purePorts, "Health.Check",
                HttpIngress.of("GET", "/health", Map.of(), Map.of(), ""));
        assertEquals(200, health.status());
        assertEquals("{\"status\":\"UP\"}", StrictJsonCodec.writeString(health.body()));

        // 2. MNT-1: Create EUR, USD, GBP records + reject invalid/omitted currency with 422 targeting "currency"
        HttpOut createEur = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"M4-EUR\",\"title\":\"Euro Record\",\"amount\":100.50,\"currency\":\"EUR\"}"));
        assertEquals(201, createEur.status());
        Map<String, Object> recEur = Values.asMap(createEur.body());
        UUID idEur = Values.asUuid(recEur.get("id"));
        assertEquals("/records/" + idEur, createEur.headers().get("Location"));
        assertEquals("EUR", recEur.get("currency"));
        assertEquals("DRAFT", recEur.get("status"));
        assertEquals(1, Values.asInt(recEur.get("version")));

        clock.advance(Duration.ofSeconds(1));
        HttpOut createUsd = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"M4-USD\",\"title\":\"Dollar Record\",\"amount\":200.00,\"currency\":\"USD\"}"));
        assertEquals(201, createUsd.status());
        UUID idUsd = Values.asUuid(Values.asMap(createUsd.body()).get("id"));
        assertEquals("USD", Values.asMap(createUsd.body()).get("currency"));

        clock.advance(Duration.ofSeconds(1));
        HttpOut createGbp = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"M4-GBP\",\"title\":\"Pound Record\",\"amount\":300.25,\"currency\":\"GBP\"}"));
        assertEquals(201, createGbp.status());
        UUID idGbp = Values.asUuid(Values.asMap(createGbp.body()).get("id"));
        assertEquals("GBP", Values.asMap(createGbp.body()).get("currency"));

        for (String badBody : List.of(
                "{\"code\":\"BAD-JPY\",\"title\":\"JPY\",\"amount\":10,\"currency\":\"JPY\"}",
                "{\"code\":\"BAD-BLK\",\"title\":\"Blank\",\"amount\":10,\"currency\":\"\"}",
                "{\"code\":\"BAD-OMT\",\"title\":\"Omitted\",\"amount\":10}")) {
            ApiErrorResponse err = assertApiError(
                    invokePure(artifacts, purePorts, "Record.Create",
                            HttpIngress.of("POST", "/records", Map.of(), Map.of(), badBody)),
                    422, "VALIDATION_ERROR", "VALIDATION", "/records");
            assertTrue(err.fieldErrors().stream().anyMatch(v -> "currency".equals(v.field())),
                    "Expected currency fieldError for body: " + badBody);
        }

        // Duplicate code -> 409
        assertApiError(invokePure(artifacts, purePorts, "Record.Create",
                        HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                                "{\"code\":\"M4-EUR\",\"title\":\"Dup\",\"amount\":50,\"currency\":\"USD\"}")),
                409, "DUPLICATE_CODE", "DB_CONSTRAINT", "/records");

        // 3. GET /records/{id} and GET /records preserve currency; ?status=BOGUS stays 400 BAD_REQUEST
        HttpOut getUsd = invokePure(artifacts, purePorts, "Record.Get",
                HttpIngress.of("GET", "/records/" + idUsd, Map.of("id", idUsd.toString()), Map.of(), ""));
        assertEquals(200, getUsd.status());
        assertEquals("USD", Values.asMap(getUsd.body()).get("currency"));

        HttpOut listAll = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "0", "size", "10"), ""));
        assertEquals(200, listAll.status());
        PageResult<Map<String, Object>> page = (PageResult<Map<String, Object>>) listAll.body();
        assertEquals(List.of("GBP", "USD", "EUR"), page.items().stream().map(m -> String.valueOf(m.get("currency"))).toList());

        assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("status", "BOGUS"), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records");

        // 4. MNT-1 + MNT-2: Update currency, transition DRAFT/ACTIVE -> ARCHIVED (200), then reject PUT on ARCHIVED (409)
        clock.advance(Duration.ofSeconds(1));
        HttpOut updToActive = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + idEur, Map.of("id", idEur.toString()), Map.of(),
                        "{\"title\":\"Euro Active\",\"amount\":150.75,\"currency\":\"USD\",\"status\":\"ACTIVE\",\"expectedVersion\":1}"));
        assertEquals(200, updToActive.status());
        assertEquals(2, Values.asInt(Values.asMap(updToActive.body()).get("version")));
        assertEquals("USD", Values.asMap(updToActive.body()).get("currency"));

        // Invalid currency on PUT -> 422 targeting "currency"
        for (String badPut : List.of(
                "{\"title\":\"X\",\"amount\":10,\"currency\":\"JPY\",\"status\":\"ACTIVE\",\"expectedVersion\":2}",
                "{\"title\":\"X\",\"amount\":10,\"currency\":\"\",\"status\":\"ACTIVE\",\"expectedVersion\":2}",
                "{\"title\":\"X\",\"amount\":10,\"status\":\"ACTIVE\",\"expectedVersion\":2}")) {
            ApiErrorResponse err = assertApiError(
                    invokePure(artifacts, purePorts, "Record.Update",
                            HttpIngress.of("PUT", "/records/" + idEur, Map.of("id", idEur.toString()), Map.of(), badPut)),
                    422, "VALIDATION_ERROR", "VALIDATION", "/records/" + idEur);
            assertTrue(err.fieldErrors().stream().anyMatch(v -> "currency".equals(v.field())));
        }

        // Stale expectedVersion on non-archived record -> 409 OPTIMISTIC_LOCK_CONFLICT
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + idEur, Map.of("id", idEur.toString()), Map.of(),
                                "{\"title\":\"Stale\",\"amount\":10,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":1}")),
                409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "/records/" + idEur);

        // ACTIVE -> ARCHIVED succeeds (200, version 3)
        clock.advance(Duration.ofSeconds(1));
        HttpOut activeToArchived = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + idEur, Map.of("id", idEur.toString()), Map.of(),
                        "{\"title\":\"Invoice \\\"Alpha\\\", Q4\",\"amount\":245.50,\"currency\":\"GBP\",\"status\":\"ARCHIVED\",\"expectedVersion\":2}"));
        assertEquals(200, activeToArchived.status());
        Map<String, Object> archivedRec = Values.asMap(activeToArchived.body());
        assertEquals(3, Values.asInt(archivedRec.get("version")));
        assertEquals("ARCHIVED", archivedRec.get("status"));
        assertEquals("GBP", archivedRec.get("currency"));

        // DRAFT -> ARCHIVED succeeds (200, version 2)
        HttpOut draftToArchived = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + idGbp, Map.of("id", idGbp.toString()), Map.of(),
                        "{\"title\":\"Draft Archived\",\"amount\":300.25,\"currency\":\"GBP\",\"status\":\"ARCHIVED\",\"expectedVersion\":1}"));
        assertEquals(200, draftToArchived.status());
        assertEquals("ARCHIVED", Values.asMap(draftToArchived.body()).get("status"));
        assertEquals(2, Values.asInt(Values.asMap(draftToArchived.body()).get("version")));

        // Any PUT against ARCHIVED MUST return 409 ARCHIVED_RECORD_IMMUTABLE / INVARIANT without mutating record
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + idEur, Map.of("id", idEur.toString()), Map.of(),
                                "{\"title\":\"Blocked\",\"amount\":999,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":3}")),
                409, "ARCHIVED_RECORD_IMMUTABLE", "INVARIANT", "/records/" + idEur);
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + idGbp, Map.of("id", idGbp.toString()), Map.of(),
                                "{\"title\":\"Blocked\",\"amount\":999,\"currency\":\"EUR\",\"status\":\"ARCHIVED\",\"expectedVersion\":2}")),
                409, "ARCHIVED_RECORD_IMMUTABLE", "INVARIANT", "/records/" + idGbp);

        HttpOut stillArchived = invokePure(artifacts, purePorts, "Record.Get",
                HttpIngress.of("GET", "/records/" + idEur, Map.of("id", idEur.toString()), Map.of(), ""));
        assertEquals(3, Values.asInt(Values.asMap(stillArchived.body()).get("version")));
        assertEquals("Invoice \"Alpha\", Q4", Values.asMap(stillArchived.body()).get("title"));

        // Unknown UUID on PUT -> 404
        UUID missingId = UUID.fromString("00000000-0000-4000-8000-999999999999");
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + missingId, Map.of("id", missingId.toString()), Map.of(),
                                "{\"title\":\"Ghost\",\"amount\":10,\"currency\":\"EUR\",\"status\":\"DRAFT\",\"expectedVersion\":1}")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + missingId);

        // 5. MNT-3: Export JSON ("" / {} / {"format":"JSON"}) and CSV ({"format":"CSV"}) with checksumSha256
        for (String jsonReq : List.of("", "{}", "{\"format\":\"JSON\"}")) {
            Instant exportTs = clock.advance(Duration.ofSeconds(1));
            HttpOut expOut = invokePure(artifacts, purePorts, "Record.Export",
                    HttpIngress.of("POST", "/records/" + idEur + "/export", Map.of("id", idEur.toString()), Map.of(), jsonReq));
            assertEquals(200, expOut.status());
            Map<String, Object> expRes = Values.asMap(expOut.body());
            assertEquals(idEur, Values.asUuid(expRes.get("recordId")));
            assertEquals("JSON", expRes.get("format"));
            String expectedFile = "record-" + idEur + ".json";
            assertEquals(expectedFile, expRes.get("fileName"));
            assertEquals(exportTs, Values.asTime(expRes.get("exportedAt")));

            byte[] writtenBytes = memFs.readFile(expectedFile).orElseThrow();
            assertEquals(writtenBytes.length, Values.asInt(expRes.get("bytesWritten")));
            String sha = String.valueOf(expRes.get("checksumSha256"));
            assertTrue(SHA256_HEX_PATTERN.matcher(sha).matches());
            assertEquals(JvmSha256Port.INSTANCE.sha256Hex(writtenBytes), sha);

            Map<String, Object> doc = StrictJsonCodec.readMap(new String(writtenBytes, StandardCharsets.UTF_8));
            assertEquals(10, doc.size(), "ExportedRecordFile must have 10 fields including currency");
            assertEquals("GBP", doc.get("currency"));
            assertEquals("Invoice \"Alpha\", Q4", doc.get("title"));
            assertEquals(exportTs.toString(), doc.get("exportedAt"));
        }

        // CSV Export on idEur (has title with quotes & comma: 'Invoice "Alpha", Q4' and amount 245.50 -> 245.5)
        Instant csvTs = clock.advance(Duration.ofSeconds(1));
        HttpOut csvOut = invokePure(artifacts, purePorts, "Record.Export",
                HttpIngress.of("POST", "/records/" + idEur + "/export", Map.of("id", idEur.toString()), Map.of(),
                        "{\"format\":\"CSV\"}"));
        assertEquals(200, csvOut.status());
        Map<String, Object> csvRes = Values.asMap(csvOut.body());
        assertEquals("CSV", csvRes.get("format"));
        assertEquals("record-" + idEur + ".csv", csvRes.get("fileName"));
        byte[] csvBytes = memFs.readFile("record-" + idEur + ".csv").orElseThrow();
        assertEquals(csvBytes.length, Values.asInt(csvRes.get("bytesWritten")));
        String csvSha = String.valueOf(csvRes.get("checksumSha256"));
        assertTrue(SHA256_HEX_PATTERN.matcher(csvSha).matches());
        assertEquals(JvmSha256Port.INSTANCE.sha256Hex(csvBytes), csvSha);

        String csvText = new String(csvBytes, StandardCharsets.UTF_8);
        assertTrue(csvText.endsWith("\n"));
        String[] csvLines = csvText.split("\n", -1);
        assertEquals(3, csvLines.length);
        assertEquals(EXPECTED_CSV_HEADER, csvLines[0]);
        assertEquals("", csvLines[2]);
        String expectedCsvRow = idEur + ",M4-EUR,\"Invoice \"\"Alpha\"\", Q4\",245.5,GBP,ARCHIVED,3,"
                + archivedRec.get("createdAt") + "," + archivedRec.get("updatedAt") + "," + csvTs;
        assertEquals(expectedCsvRow, csvLines[1]);

        // Unsupported export format -> 422 targeting "format"
        ApiErrorResponse xmlErr = assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + idEur + "/export",
                                Map.of("id", idEur.toString()), Map.of(), "{\"format\":\"XML\"}")),
                422, "VALIDATION_ERROR", "VALIDATION", "/records/" + idEur + "/export");
        assertTrue(xmlErr.fieldErrors().stream().anyMatch(v -> "format".equals(v.field())));

        // Unknown UUID export -> 404 without writing file
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + missingId + "/export",
                                Map.of("id", missingId.toString()), Map.of(), "{\"format\":\"CSV\"}")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + missingId + "/export");
        assertTrue(memFs.readFile("record-" + missingId + ".csv").isEmpty());

        // FS I/O fault -> 503 EXPORT_IO_FAILURE / FS_IO
        memFs.setFailAllWrites(true);
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + idUsd + "/export",
                                Map.of("id", idUsd.toString()), Map.of(), "{\"format\":\"CSV\"}")),
                503, "EXPORT_IO_FAILURE", "FS_IO", "/records/" + idUsd + "/export");
        memFs.setFailAllWrites(false);

        // 6. Delete -> 204, then GET -> 404, then Delete -> 404
        HttpOut del = invokePure(artifacts, purePorts, "Record.Delete",
                HttpIngress.of("DELETE", "/records/" + idUsd, Map.of("id", idUsd.toString()), Map.of(), ""));
        assertEquals(204, del.status());
        assertNull(del.body());
        assertApiError(invokePure(artifacts, purePorts, "Record.Get",
                        HttpIngress.of("GET", "/records/" + idUsd, Map.of("id", idUsd.toString()), Map.of(), "")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + idUsd);
        assertApiError(invokePure(artifacts, purePorts, "Record.Delete",
                        HttpIngress.of("DELETE", "/records/" + idUsd, Map.of("id", idUsd.toString()), Map.of(), "")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + idUsd);
    }

    @Test
    void codecAndHashHelpersHandleBytesMapsListsOptsAndRfc4180Escaping() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.fromString("11111111-2222-4333-8444-555555555555"));
        row.put("title", "Line1\n\"Quoted\", Cell\rEnd");
        row.put("amount", new BigDecimal("100.00"));
        row.put("optPresent", Opt.some("YES"));
        row.put("optMissing", Opt.none());
        row.put("nullField", null);

        byte[] csvBytes = RuntimeSupportTemplate.codecToCsv(
                row, List.of("id", "title", "amount", "optPresent", "optMissing", "nullField"));
        String csv = new String(csvBytes, StandardCharsets.UTF_8);
        assertEquals(
                "id,title,amount,optPresent,optMissing,nullField\n"
                        + "11111111-2222-4333-8444-555555555555,\"Line1\n\"\"Quoted\"\", Cell\rEnd\",100,YES,,\n",
                csv
        );

        byte[] jsonBytes = RuntimeSupportTemplate.codecToJson(Map.of("k", "v", "n", new BigDecimal("12.30")));
        assertArrayEquals(StrictJsonCodec.writeBytes(Map.of("k", "v", "n", new BigDecimal("12.30"))), jsonBytes);

        EvidenceVector ports = EvidenceVector.builder()
                .http(new MemHttpPort(FixedClockPort.utc2026()))
                .db(new MemDbPort())
                .fs(new MemFsPort())
                .clock(FixedClockPort.utc2026())
                .id(new SeqUuidPort(1L))
                .hash(JvmSha256Port.INSTANCE)
                .build();

        assertEquals(JvmSha256Port.INSTANCE.sha256Hex(csvBytes),
                RuntimeSupportTemplate.hashSha256Hex(ports, csvBytes));
        assertEquals(JvmSha256Port.INSTANCE.sha256Hex(StrictJsonCodec.writeBytes(Map.of("a", 1))),
                RuntimeSupportTemplate.hashSha256Hex(ports, Map.of("a", 1)));
        assertEquals(JvmSha256Port.INSTANCE.sha256Hex(StrictJsonCodec.writeBytes(List.of("x", 2))),
                RuntimeSupportTemplate.hashSha256Hex(ports, List.of("x", 2)));
        assertEquals(JvmSha256Port.INSTANCE.sha256Hex("plain".getBytes(StandardCharsets.UTF_8)),
                RuntimeSupportTemplate.hashSha256Hex(ports, "plain"));
    }

    @Test
    void bytecodeCapabilityIsolationJavapAndXverifyAllPassOnM4ArtifactsAndUberJar(@TempDir Path tempDir) throws Exception {
        String source = loadM4Source();
        CompiledJvmUnit unit = compiler.compileToJvm("bench01_m4.ros", source);
        assertEquals(7, unit.artifactClassBinaryNames().size());

        String javapTool = resolveJdkTool("javap");
        String javaTool = resolveJdkTool("java");

        for (Map.Entry<String, String> entry : unit.artifactClassBinaryNames().entrySet()) {
            String relClassPath = entry.getValue().replace('.', '/') + ".class";
            byte[] bytes = Objects.requireNonNull(unit.classFiles().get(relClassPath),
                    "Missing classfile for artifact " + entry.getKey());

            assertTrue(CapabilityBytecodeVerifier.inspect(bytes).isEmpty(),
                    "Capability violations in " + entry.getKey());
            CapabilityBytecodeVerifier.verifyClass(bytes);

            Path classFile = tempDir.resolve(entry.getKey().replace('.', '_') + ".class");
            Files.write(classFile, bytes);

            Process javapProc = new ProcessBuilder(javapTool, "-v", "-p", classFile.toString())
                    .redirectErrorStream(true)
                    .start();
            String javapOut = new String(javapProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, javapProc.waitFor(), "javap failed for " + entry.getKey() + ":\n" + javapOut);
            assertTrue(javapOut.contains("major version: 65"),
                    "Expected JVM 21 major version 65 in " + entry.getKey());
            assertFalse(javapOut.contains("dev/rosetta/compiler"),
                    "Artifact bytecode must never reference compiler classes: " + entry.getKey());
        }

        // Verify RosettaCli compile + java -Xverify:all -Djdk.tracePinnedThreads=full --verify
        Path tempJar = tempDir.resolve("bench01-m4-verify.jar");
        ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        int exit = RosettaCli.run(
                new String[]{"compile", m4SourcePath().toString(), tempJar.toString()},
                new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                new PrintStream(cliErr, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, exit, "RosettaCli compile failed: " + cliErr.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(tempJar));

        verifyUberJarExternal(javaTool, tempJar);

        Path benchOutJar = resolveRepoRoot().resolve("bench-out").resolve("bench-01-rosetta-m4.jar");
        if (Files.isRegularFile(benchOutJar)) {
            verifyUberJarExternal(javaTool, benchOutJar);
        }
    }

    private static void verifyUberJarExternal(String javaTool, Path jarPath) throws Exception {
        Process verifyProc = new ProcessBuilder(
                javaTool, "-Xverify:all", "-Djdk.tracePinnedThreads=full", "-jar", jarPath.toString(), "--verify"
        ).redirectErrorStream(true).start();
        String verifyOut = new String(verifyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, verifyProc.waitFor(), "java -Xverify:all failed on " + jarPath + ":\n" + verifyOut);
        assertTrue(verifyOut.contains("ROSETTA_VERIFY_OK:bench_01_rosetta"), "Unexpected verify output: " + verifyOut);
        assertFalse(verifyOut.contains("onPinned"), "Virtual thread pinning detected:\n" + verifyOut);
    }

    @Test
    @SuppressWarnings("unchecked")
    void liveH2JdbcNioFsM4FaultInjectionAndReplayCapsuleCompactionWithGdprGuard(@TempDir Path tempDir) throws Exception {
        Path sourcePath = m4SourcePath();
        String source = loadM4Source();
        CompiledJvmUnit unit = compiler.compileToJvm("bench01_m4.ros", source);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        Path exportDir = tempDir.resolve("exports");
        String h2Url = "jdbc:h2:mem:m4_live_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";

        List<String> diagLines = new CopyOnWriteArrayList<>();
        List<ReplayCapsule> capturedCapsules = new CopyOnWriteArrayList<>();

        try (JdbcDbPort jdbcDb = JdbcDbPort.create(h2Url, "sa", "", unit.ddlSql())) {
            NioFsPort nioFs = new NioFsPort(exportDir);
            EvidenceVector prodPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort(ClockPort.system()))
                    .db(jdbcDb)
                    .fs(nioFs)
                    .clock(ClockPort.system())
                    .id(IdPort.random())
                    .hash(HashPort.sha256())
                    .build();

            LoomHttpServer server = LoomHttpServer.builder(prodPorts)
                    .port(0)
                    .dagIndex(unit.dagIndex())
                    .diagnosticSink(diagLines::add)
                    .capsuleSink(capturedCapsules::add)
                    .route("GET", "/health", "Health.Check",
                            unit.dagIndex().artifact("Health.Check").artifactHash(), artifacts.get("Health.Check"))
                    .route("POST", "/records", "Record.Create",
                            unit.dagIndex().artifact("Record.Create").artifactHash(), artifacts.get("Record.Create"))
                    .route("GET", "/records", "Record.List",
                            unit.dagIndex().artifact("Record.List").artifactHash(), artifacts.get("Record.List"))
                    .route("GET", "/records/{id}", "Record.Get",
                            unit.dagIndex().artifact("Record.Get").artifactHash(), artifacts.get("Record.Get"))
                    .route("PUT", "/records/{id}", "Record.Update",
                            unit.dagIndex().artifact("Record.Update").artifactHash(), artifacts.get("Record.Update"))
                    .route("DELETE", "/records/{id}", "Record.Delete",
                            unit.dagIndex().artifact("Record.Delete").artifactHash(), artifacts.get("Record.Delete"))
                    .route("POST", "/records/{id}/export", "Record.Export",
                            unit.dagIndex().artifact("Record.Export").artifactHash(), artifacts.get("Record.Export"))
                    .build()
                    .start();

            try (server) {
                HttpClient client = HttpClient.newHttpClient();
                String baseUrl = "http://127.0.0.1:" + server.boundPort();

                // FLT-1B: Unmapped DB CHECK constraint with MNT-1 currency payload
                try (Connection c = jdbcDb.dataSource().getConnection(); Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> '__FLT1_TRIGGER__')");
                }
                HttpResponse<String> flt1Resp;
                try {
                    flt1Resp = sendJson(client, baseUrl + "/records", "POST",
                            "{\"code\":\"FLT1B-M4\",\"title\":\"__FLT1_TRIGGER__\",\"amount\":20.0,\"currency\":\"EUR\"}");
                } finally {
                    try (Connection c = jdbcDb.dataSource().getConnection(); Statement st = c.createStatement()) {
                        st.execute("ALTER TABLE records DROP CONSTRAINT IF EXISTS ck_flt1_forbidden_title");
                    }
                }
                assertEquals(500, flt1Resp.statusCode());
                assertFalse(LEAK_PATTERN.matcher(flt1Resp.body()).find());

                assertEquals(1, diagLines.size());
                assertEquals(1, capturedCapsules.size());
                String flt1EnvLine = diagLines.get(0);
                UnifiedDiagnosticEnvelope flt1Env = assertSingleLineEnvelope(
                        flt1EnvLine, "PORT", "DB_CONSTRAINT", "Record.Create#saved");

                ReplayCapsule cap1 = capturedCapsules.get(0);
                ReplayCapsule cap1Restored = ReplayCapsule.fromJson(cap1.toJson());
                ReplayRunner.replay(artifacts.get("Record.Create"), cap1Restored, unit.dagIndex());
                ReplayResult rr1 = ReplayRunner.replay(artifacts.get("Record.Create"), cap1Restored, unit.dagIndex());
                assertEquals(flt1Env, rr1.diagnostic());
                assertTrue(rr1.durationMillis() < 5.0, "FLT-1B replay exceeded 5 ms: " + rr1.durationMillis());

                Path cap1File = tempDir.resolve("flt1b-m4-capsule.json");
                Files.writeString(cap1File, cap1.toJson(), StandardCharsets.UTF_8);
                assertEquals(cap1.expectedDiagnostic(),
                        assertSingleLineEnvelope(runCliReplayExpectSuccess(sourcePath, cap1File),
                                "PORT", "DB_CONSTRAINT", "Record.Create#saved"));

                // FLT-2: Directory obstacle + JSON & CSV recovery with SHA-256 verification
                HttpResponse<String> seedResp = sendJson(client, baseUrl + "/records", "POST",
                        "{\"code\":\"FLT2-M4\",\"title\":\"FLT2 \\\"Export\\\", Target\",\"amount\":77.7,\"currency\":\"GBP\"}");
                assertEquals(201, seedResp.statusCode());
                String recordId = String.valueOf(StrictJsonCodec.readMap(seedResp.body()).get("id"));

                Path obstacleDir = exportDir.resolve("record-" + recordId + ".json");
                Files.createDirectories(obstacleDir);
                Files.writeString(obstacleDir.resolve("blocker.txt"), "obstacle\n", StandardCharsets.UTF_8);
                HttpResponse<String> flt2Resp;
                try {
                    flt2Resp = sendJson(client, baseUrl + "/records/" + recordId + "/export", "POST",
                            "{\"format\":\"JSON\"}");
                } finally {
                    deleteRecursivelyIfPresent(obstacleDir);
                }
                assertEquals(503, flt2Resp.statusCode());
                assertFalse(LEAK_PATTERN.matcher(flt2Resp.body()).find());
                assertZeroTmpFiles(exportDir);

                assertEquals(2, diagLines.size());
                String flt2EnvLine = diagLines.get(1);
                UnifiedDiagnosticEnvelope flt2Env = assertSingleLineEnvelope(
                        flt2EnvLine, "PORT", "FS_IO", "Record.Export#bytesWritten");

                ReplayCapsule cap2 = capturedCapsules.get(1);
                ReplayCapsule cap2Restored = ReplayCapsule.fromJson(cap2.toJson());
                ReplayRunner.replay(artifacts.get("Record.Export"), cap2Restored, unit.dagIndex());
                ReplayResult rr2 = ReplayRunner.replay(artifacts.get("Record.Export"), cap2Restored, unit.dagIndex());
                assertEquals(flt2Env, rr2.diagnostic());
                assertTrue(rr2.durationMillis() < 5.0, "FLT-2 replay exceeded 5 ms: " + rr2.durationMillis());

                // Verify live JSON & CSV recovery on disk
                HttpResponse<String> okJson = sendJson(client, baseUrl + "/records/" + recordId + "/export", "POST",
                        "{\"format\":\"JSON\"}");
                assertEquals(200, okJson.statusCode());
                Map<String, Object> jsonRes = StrictJsonCodec.readMap(okJson.body());
                byte[] diskJson = Files.readAllBytes(exportDir.resolve("record-" + recordId + ".json"));
                assertEquals(diskJson.length, Values.asInt(jsonRes.get("bytesWritten")));
                assertEquals(JvmSha256Port.INSTANCE.sha256Hex(diskJson), jsonRes.get("checksumSha256"));

                HttpResponse<String> okCsv = sendJson(client, baseUrl + "/records/" + recordId + "/export", "POST",
                        "{\"format\":\"CSV\"}");
                assertEquals(200, okCsv.statusCode());
                Map<String, Object> csvRes = StrictJsonCodec.readMap(okCsv.body());
                byte[] diskCsv = Files.readAllBytes(exportDir.resolve("record-" + recordId + ".csv"));
                assertEquals(diskCsv.length, Values.asInt(csvRes.get("bytesWritten")));
                assertEquals(JvmSha256Port.INSTANCE.sha256Hex(diskCsv), csvRes.get("checksumSha256"));
                String csvStr = new String(diskCsv, StandardCharsets.UTF_8);
                assertTrue(csvStr.startsWith(EXPECTED_CSV_HEADER + "\n"));
                assertTrue(csvStr.contains("\"FLT2 \"\"Export\"\", Target\",77.7,GBP,DRAFT,1,"));
                assertZeroTmpFiles(exportDir);

                // FLT-3A: 8 concurrent PUTs on version 1 -> 1x 200, 7x 409 OPTIMISTIC_LOCK_CONFLICT, 0x 5xx
                HttpResponse<String> raceSeed = sendJson(client, baseUrl + "/records", "POST",
                        "{\"code\":\"FLT3A-M4\",\"title\":\"Race Target\",\"amount\":150.0,\"currency\":\"EUR\"}");
                assertEquals(201, raceSeed.statusCode());
                String raceId = String.valueOf(StrictJsonCodec.readMap(raceSeed.body()).get("id"));

                List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>(8);
                for (int i = 0; i < 8; i++) {
                    String putJson = "{\"title\":\"Contender " + i + "\",\"amount\":" + (200 + i)
                            + ",\"currency\":\"USD\",\"status\":\"ACTIVE\",\"expectedVersion\":1}";
                    HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/records/" + raceId))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(putJson, StandardCharsets.UTF_8))
                            .build();
                    futures.add(client.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)));
                }
                List<HttpResponse<String>> raceResponses = futures.stream().map(CompletableFuture::join).toList();
                long wins = raceResponses.stream().filter(r -> r.statusCode() == 200).count();
                long conflicts = raceResponses.stream().filter(r -> r.statusCode() == 409).count();
                long errs5xx = raceResponses.stream().filter(r -> r.statusCode() >= 500).count();
                assertEquals(1L, wins, "Expected exactly 1 concurrent PUT winner");
                assertEquals(7L, conflicts, "Expected exactly 7 optimistic lock conflicts");
                assertEquals(0L, errs5xx, "Expected zero 5xx responses during FLT-3A race");

                // MNT-2 live H2 check: transition to ARCHIVED then block further PUT with 409 ARCHIVED_RECORD_IMMUTABLE
                HttpResponse<String> archOk = sendJson(client, baseUrl + "/records/" + raceId, "PUT",
                        "{\"title\":\"Race Archived\",\"amount\":250.0,\"currency\":\"GBP\",\"status\":\"ARCHIVED\",\"expectedVersion\":2}");
                assertEquals(200, archOk.statusCode());
                HttpResponse<String> archBlocked = sendJson(client, baseUrl + "/records/" + raceId, "PUT",
                        "{\"title\":\"Illegal Edit\",\"amount\":300.0,\"currency\":\"EUR\",\"status\":\"ACTIVE\",\"expectedVersion\":3}");
                assertEquals(409, archBlocked.statusCode());
                Map<String, Object> archBlockedBody = StrictJsonCodec.readMap(archBlocked.body());
                assertEquals("ARCHIVED_RECORD_IMMUTABLE", archBlockedBody.get("code"));
                assertEquals("INVARIANT", archBlockedBody.get("category"));

                System.out.println("[M4-ENV-FLT1B] " + flt1EnvLine);
                System.out.println("[M4-ENV-FLT2] " + flt2EnvLine);
            }
        }
    }

    @Test
    void replayCapsuleRecorderEnforces16CharCompactionUuidShorteningAndGdprGuards() {
        Map<String, Sensitivity> sens = Map.of(
                "secretToken", Sensitivity.SECRET,
                "patientEmail", Sensitivity.PII
        );
        DagIndex.ArtifactDagInfo dagInfo = new DagIndex.ArtifactDagInfo(
                "Patient.Check",
                "h:pat1",
                List.of(
                        new DagIndex.NodeDagInfo("rawId", 0, List.of(), Map.of()),
                        new DagIndex.NodeDagInfo("longLabel", 1, List.of(), Map.of()),
                        new DagIndex.NodeDagInfo("piiNode", 2, List.of(), Map.of("$self", Sensitivity.PII)),
                        new DagIndex.NodeDagInfo("secNode", 3, List.of(), Map.of("$self", Sensitivity.SECRET)),
                        new DagIndex.NodeDagInfo("failOp", 4, List.of("rawId", "longLabel"), Map.of())
                ),
                sens
        );
        DagIndex dagIndex = new DagIndex("0.1", Map.of("Patient.Check", dagInfo));
        PrivacyScrubber scrubber = new PrivacyScrubber("gdpr-slice-compaction-key");

        UUID sampleUuid = UUID.fromString("abcdef12-3456-4789-8abc-def012345678");
        ExecutionTraceBuffer trace1 = new ExecutionTraceBuffer();
        trace1.recordNode("rawId", 0, sampleUuid.toString());
        trace1.recordNode("longLabel", 1, "ABCDEFGHIJKLMNOPQRSTUVWXYZ_0123456789");
        trace1.enterNode("failOp", 4);
        trace1.recordPortCall("failOp", "Fs", "writeAtomic", List.of("f.json", 10),
                dev.rosetta.runtime.core.Outcome.err("IoFail", Map.of("errno", "EACCES", "reason", "denied")));

        UnifiedDiagnosticEnvelope env1 = ReplayCapsuleRecorder.buildDiagnosticFromTrace(
                "Patient.Check", "failOp", trace1.lastFailedPortCall().orElseThrow(),
                trace1, dagIndex, scrubber, "cap:112233");
        assertEquals("u:abcdef12", env1.slice().get("rawId"), "UUID slice value must shorten to u:<8hex>");
        assertEquals("ABCDEFGHIJKLMNOP", env1.slice().get("longLabel"), "Scalar slice value must cap at 16 chars");

        // Verify GDPR tokens ([REDACTED] and hmac:<8hex>|len:<n>) bypass 16-char truncation untouched
        DagIndex.ArtifactDagInfo gdprDag = new DagIndex.ArtifactDagInfo(
                "Patient.CheckGdpr",
                "h:pat2",
                List.of(
                        new DagIndex.NodeDagInfo("piiNode", 0, List.of(), Map.of("$self", Sensitivity.PII)),
                        new DagIndex.NodeDagInfo("secNode", 1, List.of(), Map.of("$self", Sensitivity.SECRET)),
                        new DagIndex.NodeDagInfo("failOp", 2, List.of("piiNode", "secNode"), Map.of())
                ),
                sens
        );
        DagIndex gdprIndex = new DagIndex("0.1", Map.of("Patient.CheckGdpr", gdprDag));
        ExecutionTraceBuffer trace2 = new ExecutionTraceBuffer();
        trace2.recordNode("piiNode", 0, "mario.rossi@example.org");
        trace2.recordNode("secNode", 1, "super-secret-api-key-9999");
        trace2.enterNode("failOp", 2);
        trace2.recordPortCall("failOp", "Fs", "writeAtomic", List.of("f.json", 10),
                dev.rosetta.runtime.core.Outcome.err("IoFail", Map.of("errno", "EACCES", "reason", "denied")));

        ReplayCapsule capsule = ReplayCapsuleRecorder.recordFault(
                "Patient.CheckGdpr",
                "h:pat2",
                42L,
                HttpIngress.of("POST", "/patients", Map.of(), Map.of(),
                        "{\"patientEmail\":\"mario.rossi@example.org\",\"secretToken\":\"super-secret-api-key-9999\"}"),
                trace2,
                gdprIndex,
                scrubber
        );
        UnifiedDiagnosticEnvelope env2 = capsule.expectedDiagnostic();
        String piiSlice = String.valueOf(env2.slice().get("piiNode"));
        assertTrue(piiSlice.startsWith("hmac:") && piiSlice.endsWith("|len:23"),
                "GDPR hmac token must NOT be truncated at 16 chars: " + piiSlice);
        assertEquals(PrivacyScrubber.REDACTED, env2.slice().get("secNode"));

        String capsuleJson = capsule.toJson();
        assertFalse(capsuleJson.contains("mario.rossi@example.org"), "Plaintext PII leaked in ReplayCapsule");
        assertFalse(capsuleJson.contains("super-secret-api-key-9999"), "Plaintext SECRET leaked in ReplayCapsule");
        assertTrue(capsuleJson.contains("[REDACTED]"));
        assertNotEquals("mario.rossi@example.org", Values.asMap(StrictJsonCodec.readMap(
                ((HttpIngress) capsule.ingress()).rawBody())).get("patientEmail"));
    }

    private static HttpOut invokePure(
            Map<String, ArtifactInvoker> artifacts,
            EvidenceVector ports,
            String artifactName,
            HttpIngress ingress
    ) {
        ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
        EvidenceVector reqPorts = ports.withHttp(ports.http().withRequestContext(ingress.rawPath(), ports.clock()));
        return (HttpOut) artifacts.get(artifactName).invoke(reqPorts, trace, ingress);
    }

    private static ApiErrorResponse assertApiError(
            HttpOut out,
            int expectedStatus,
            String expectedCode,
            String expectedCategory,
            String expectedPath
    ) {
        assertEquals(expectedStatus, out.status(), "Unexpected HTTP status for " + expectedPath);
        ApiErrorResponse err = assertInstanceOf(ApiErrorResponse.class, out.body());
        assertEquals(expectedCode, err.code());
        assertEquals(expectedCategory, err.category());
        assertEquals(expectedPath, err.path());
        assertFalse(LEAK_PATTERN.matcher(StrictJsonCodec.writeString(err)).find(),
                "Error payload leaked internal detail: " + err);
        return err;
    }

    private static UnifiedDiagnosticEnvelope assertSingleLineEnvelope(
            String jsonLine,
            String expectedStage,
            String expectedCode,
            String expectedOrigin
    ) {
        assertNotNull(jsonLine);
        assertFalse(jsonLine.contains("\n") || jsonLine.contains("\r"),
                "Diagnostic envelope must be single-line JSON: " + jsonLine);
        JsonNode tree = StrictJsonCodec.readTree(jsonLine);
        assertEquals(8, tree.size(), "Envelope must have exactly 8 keys: " + jsonLine);
        for (String k : ENVELOPE_KEYS) {
            assertTrue(tree.has(k), "Missing key '" + k + "' in envelope: " + jsonLine);
        }
        assertFalse(jsonLine.contains("java.lang.") || jsonLine.contains("org.h2.") || jsonLine.contains("org.springframework."),
                "Diagnostic envelope must not contain framework stack noise: " + jsonLine);

        UnifiedDiagnosticEnvelope env = UnifiedDiagnosticEnvelope.fromJson(jsonLine);
        assertEquals(expectedStage, env.stage());
        assertEquals(expectedCode, env.code());
        assertEquals(expectedOrigin, env.origin());
        return env;
    }

    private static String runCliReplayExpectSuccess(Path sourcePath, Path capsuleFile) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int exit = RosettaCli.run(
                new String[]{"replay", sourcePath.toString(), capsuleFile.toString()},
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        String outStr = outBuf.toString(StandardCharsets.UTF_8).trim();
        String errStr = errBuf.toString(StandardCharsets.UTF_8).trim();
        assertEquals(0, exit, "RosettaCli replay failed (stderr=" + errStr + ")");
        return outStr;
    }

    private static HttpResponse<String> sendJson(
            HttpClient client,
            String url,
            String method,
            String jsonBody
    ) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
        if (jsonBody == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void assertZeroTmpFiles(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> tmpFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".tmp"))
                    .toList();
            assertTrue(tmpFiles.isEmpty(), "Expected zero *.tmp files in " + dir + ", found: " + tmpFiles);
        }
    }

    private static void deleteRecursivelyIfPresent(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(java.util.Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }
}
