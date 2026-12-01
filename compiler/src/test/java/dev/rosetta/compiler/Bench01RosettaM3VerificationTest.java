package dev.rosetta.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Milestone M3 automated formal, pure-effect, causal Replay Capsule, and capability-isolation
 * verification suite exercising the real {@code examples/bench-01-rosetta/src/bench01.ros} source.
 */
class Bench01RosettaM3VerificationTest {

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

    private static Path bench01SourcePath() {
        Path p = resolveRepoRoot().resolve("examples").resolve("bench-01-rosetta").resolve("src").resolve("bench01.ros");
        assertTrue(Files.isRegularFile(p), "Expected real bench01.ros source on disk: " + p);
        return p;
    }

    private static String loadBench01Source() throws IOException {
        return Files.readString(bench01SourcePath(), StandardCharsets.UTF_8);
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
    @SuppressWarnings("unchecked")
    void pureEffectTestPureSuiteExercisesAllSevenArtifactsUnderOneSecond() throws Exception {
        String source = loadBench01Source();
        CompiledJvmUnit unit = compiler.compileToJvm("bench01.ros", source);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        assertEquals(EXPECTED_ARTIFACTS, artifacts.keySet(), "bench01.ros must expose all 7 artifacts");

        // Cold pass
        long coldStartNs = System.nanoTime();
        runFullPureEffectSuite(mainCls, artifacts);
        double coldMs = (System.nanoTime() - coldStartNs) / 1_000_000.0;

        // Warmup passes for steady-state JIT measurement
        runFullPureEffectSuite(mainCls, artifacts);
        runFullPureEffectSuite(mainCls, artifacts);

        // Warm pass
        long warmStartNs = System.nanoTime();
        runFullPureEffectSuite(mainCls, artifacts);
        double warmMs = (System.nanoTime() - warmStartNs) / 1_000_000.0;

        System.out.printf(java.util.Locale.ROOT,
                "[M3-PURE] cold_ms=%.3f warm_ms=%.3f artifacts=%d%n",
                coldMs, warmMs, artifacts.size());

        assertTrue(coldMs < 1000.0, "Cold pure-effect suite exceeded 1000 ms budget: " + coldMs + " ms");
        assertTrue(warmMs < 1000.0, "Warm pure-effect suite exceeded 1000 ms budget: " + warmMs + " ms");
    }

    @SuppressWarnings("unchecked")
    private static void runFullPureEffectSuite(
            Class<?> mainCls,
            Map<String, ArtifactInvoker> artifacts
    ) throws Exception {
        EvidenceVector purePorts = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        assertInstanceOf(MemHttpPort.class, purePorts.http());
        assertInstanceOf(MemDbPort.class, purePorts.db());
        assertInstanceOf(MemFsPort.class, purePorts.fs());
        assertInstanceOf(FixedClockPort.class, purePorts.clock());
        assertInstanceOf(SeqUuidPort.class, purePorts.id());

        MemFsPort memFs = (MemFsPort) purePorts.fs();
        FixedClockPort clock = (FixedClockPort) purePorts.clock();

        // 1. Health.Check: GET /health -> 200 {"status":"UP"}
        HttpOut health = invokePure(artifacts, purePorts, "Health.Check",
                HttpIngress.of("GET", "/health", Map.of(), Map.of(), ""));
        assertEquals(200, health.status());
        assertEquals("UP", Values.asMap(health.body()).get("status"));
        assertEquals("{\"status\":\"UP\"}", StrictJsonCodec.writeString(health.body()));

        // 2. Record.Create: happy path (201, Location header, DRAFT, version=1)
        HttpOut created1Out = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-001\",\"title\":\"Alpha Record\",\"amount\":100.50}"));
        assertEquals(201, created1Out.status());
        Map<String, Object> rec1 = Values.asMap(created1Out.body());
        UUID id1 = Values.asUuid(rec1.get("id"));
        assertEquals("/records/" + id1, created1Out.headers().get("Location"));
        assertEquals("REC-001", rec1.get("code"));
        assertEquals("Alpha Record", rec1.get("title"));
        assertEquals(0, Values.asDec(rec1.get("amount")).compareTo(new BigDecimal("100.50")));
        assertEquals("DRAFT", rec1.get("status"));
        assertEquals(1, Values.asInt(rec1.get("version")));
        assertEquals(rec1.get("createdAt"), rec1.get("updatedAt"));

        // Record.Create: 422 validation errors with non-empty fieldErrors
        HttpOut invalidCreate = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"bad code!\",\"title\":\"   \",\"amount\":0}"));
        ApiErrorResponse invalidCreateErr = assertApiError(invalidCreate, 422, "VALIDATION_ERROR", "VALIDATION", "/records");
        assertFalse(invalidCreateErr.fieldErrors().isEmpty());
        List<String> invalidCreateFields = invalidCreateErr.fieldErrors().stream().map(FieldViolation::field).toList();
        assertTrue(invalidCreateFields.containsAll(List.of("code", "title", "amount")));

        // Record.Create: 422 unknown field (additionalProperties: false)
        HttpOut extraFieldCreate = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-EXT\",\"title\":\"Extra\",\"amount\":10.0,\"unknownProp\":1}"));
        ApiErrorResponse extraFieldErr = assertApiError(extraFieldCreate, 422, "VALIDATION_ERROR", "VALIDATION", "/records");
        assertTrue(extraFieldErr.fieldErrors().stream().anyMatch(v -> "unknownProp".equals(v.field())));

        // Record.Create: 400 malformed JSON & empty body
        assertApiError(invokePure(artifacts, purePorts, "Record.Create",
                        HttpIngress.of("POST", "/records", Map.of(), Map.of(), "{broken-json")),
                400, "BAD_REQUEST", "CONTRACT", "/records");
        assertApiError(invokePure(artifacts, purePorts, "Record.Create",
                        HttpIngress.of("POST", "/records", Map.of(), Map.of(), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records");

        // Record.Create: 409 DUPLICATE_CODE / DB_CONSTRAINT
        HttpOut dupCreate = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-001\",\"title\":\"Duplicate\",\"amount\":50.00}"));
        assertApiError(dupCreate, 409, "DUPLICATE_CODE", "DB_CONSTRAINT", "/records");

        // Seed additional records across identical and advancing timestamps for deterministic pagination
        HttpOut created2Out = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-002\",\"title\":\"Tie Second\",\"amount\":20.00}"));
        assertEquals(201, created2Out.status());
        UUID id2 = Values.asUuid(Values.asMap(created2Out.body()).get("id"));
        assertTrue(id1.toString().compareTo(id2.toString()) < 0, "SeqUuid must order id1 < id2 for tie-break");

        clock.advance(Duration.ofSeconds(1));
        HttpOut created3Out = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-003\",\"title\":\"Mid Record\",\"amount\":30.00}"));
        assertEquals(201, created3Out.status());
        UUID id3 = Values.asUuid(Values.asMap(created3Out.body()).get("id"));

        clock.advance(Duration.ofSeconds(1));
        HttpOut created4Out = invokePure(artifacts, purePorts, "Record.Create",
                HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-004\",\"title\":\"Newest Record\",\"amount\":40.00}"));
        assertEquals(201, created4Out.status());
        UUID id4 = Values.asUuid(Values.asMap(created4Out.body()).get("id"));

        // Transition id2 -> ACTIVE and id3 -> ARCHIVED before List tests
        HttpOut act2 = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + id2, Map.of("id", id2.toString()), Map.of(),
                        "{\"title\":\"Tie Second Active\",\"amount\":25.00,\"status\":\"ACTIVE\",\"expectedVersion\":1}"));
        assertEquals(200, act2.status());
        HttpOut arch3 = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + id3, Map.of("id", id3.toString()), Map.of(),
                        "{\"title\":\"Mid Archived\",\"amount\":35.00,\"status\":\"ARCHIVED\",\"expectedVersion\":1}"));
        assertEquals(200, arch3.status());

        // 3. Record.List: deterministic pagination (created_at DESC, id ASC)
        HttpOut page0Out = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "0", "size", "2"), ""));
        assertEquals(200, page0Out.status());
        PageResult<Map<String, Object>> page0 = (PageResult<Map<String, Object>>) page0Out.body();
        assertEquals(0, page0.page());
        assertEquals(2, page0.size());
        assertEquals(4L, page0.totalItems());
        assertEquals(2, page0.totalPages());
        assertEquals(List.of(id4, id3), page0.items().stream().map(m -> Values.asUuid(m.get("id"))).toList());

        HttpOut page1Out = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "1", "size", "2"), ""));
        assertEquals(200, page1Out.status());
        PageResult<Map<String, Object>> page1 = (PageResult<Map<String, Object>>) page1Out.body();
        assertEquals(List.of(id1, id2), page1.items().stream().map(m -> Values.asUuid(m.get("id"))).toList());

        // Boundary sizes (1 and 100) and empty beyond-last page
        HttpOut pageSize1 = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "0", "size", "1"), ""));
        assertEquals(200, pageSize1.status());
        assertEquals(1, ((PageResult<Map<String, Object>>) pageSize1.body()).items().size());
        HttpOut pageSize100 = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "99", "size", "100"), ""));
        assertEquals(200, pageSize100.status());
        PageResult<Map<String, Object>> emptyPage = (PageResult<Map<String, Object>>) pageSize100.body();
        assertTrue(emptyPage.items().isEmpty());
        assertEquals(4L, emptyPage.totalItems());

        // Record.List: status filter
        HttpOut activeListOut = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("status", "ACTIVE", "page", "0", "size", "10"), ""));
        assertEquals(200, activeListOut.status());
        PageResult<Map<String, Object>> activeList = (PageResult<Map<String, Object>>) activeListOut.body();
        assertEquals(1L, activeList.totalItems());
        assertEquals(id2, Values.asUuid(activeList.items().get(0).get("id")));

        HttpOut draftListOut = invokePure(artifacts, purePorts, "Record.List",
                HttpIngress.of("GET", "/records", Map.of(), Map.of("status", "DRAFT", "page", "0", "size", "10"), ""));
        assertEquals(200, draftListOut.status());
        PageResult<Map<String, Object>> draftList = (PageResult<Map<String, Object>>) draftListOut.body();
        assertEquals(2L, draftList.totalItems());
        assertEquals(List.of(id4, id1), draftList.items().stream().map(m -> Values.asUuid(m.get("id"))).toList());

        // Record.List: 422 out-of-range bounds & 400 bad enum/int
        assertFalse(assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "-1"), "")),
                422, "VALIDATION_ERROR", "VALIDATION", "/records").fieldErrors().isEmpty());
        assertFalse(assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("size", "0"), "")),
                422, "VALIDATION_ERROR", "VALIDATION", "/records").fieldErrors().isEmpty());
        assertFalse(assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("size", "101"), "")),
                422, "VALIDATION_ERROR", "VALIDATION", "/records").fieldErrors().isEmpty());

        assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("status", "BOGUS"), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records");
        assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("page", "abc"), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records");
        assertApiError(invokePure(artifacts, purePorts, "Record.List",
                        HttpIngress.of("GET", "/records", Map.of(), Map.of("size", "xyz"), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records");

        // 4. Record.Get: happy path 200, unknown UUID 404, malformed UUID 400
        HttpOut getOk = invokePure(artifacts, purePorts, "Record.Get",
                HttpIngress.of("GET", "/records/" + id1, Map.of("id", id1.toString()), Map.of(), ""));
        assertEquals(200, getOk.status());
        assertEquals("REC-001", Values.asMap(getOk.body()).get("code"));

        UUID missingId = UUID.fromString("00000000-0000-4000-8000-999999999999");
        assertApiError(invokePure(artifacts, purePorts, "Record.Get",
                        HttpIngress.of("GET", "/records/" + missingId, Map.of("id", missingId.toString()), Map.of(), "")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + missingId);
        assertApiError(invokePure(artifacts, purePorts, "Record.Get",
                        HttpIngress.of("GET", "/records/not-a-uuid", Map.of("id", "not-a-uuid"), Map.of(), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records/not-a-uuid");

        // 5. Record.Update: version 1 -> 2 (200), stale 409, updating ARCHIVED allowed (200), 404, 422
        clock.advance(Duration.ofSeconds(1));
        HttpOut upd1 = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                        "{\"title\":\"Alpha Updated\",\"amount\":222.25,\"status\":\"ACTIVE\",\"expectedVersion\":1}"));
        assertEquals(200, upd1.status());
        Map<String, Object> upd1Map = Values.asMap(upd1.body());
        assertEquals(2, Values.asInt(upd1Map.get("version")));
        assertEquals("Alpha Updated", upd1Map.get("title"));
        assertEquals("ACTIVE", upd1Map.get("status"));
        assertEquals(0, Values.asDec(upd1Map.get("amount")).compareTo(new BigDecimal("222.25")));
        assertTrue(Values.asTime(upd1Map.get("updatedAt")).isAfter(Values.asTime(upd1Map.get("createdAt"))));

        // Stale version -> 409 OPTIMISTIC_LOCK_CONFLICT / CONCURRENCY
        HttpOut staleUpd = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                        "{\"title\":\"Stale\",\"amount\":999.0,\"status\":\"ARCHIVED\",\"expectedVersion\":1}"));
        assertApiError(staleUpd, 409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "/records/" + id1);

        // Transition to ARCHIVED (2 -> 3), then update ARCHIVED record (3 -> 4) allowed in v0.1
        HttpOut toArchived = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                        "{\"title\":\"Alpha Archived\",\"amount\":300.00,\"status\":\"ARCHIVED\",\"expectedVersion\":2}"));
        assertEquals(200, toArchived.status());
        assertEquals(3, Values.asInt(Values.asMap(toArchived.body()).get("version")));
        assertEquals("ARCHIVED", Values.asMap(toArchived.body()).get("status"));

        clock.advance(Duration.ofSeconds(1));
        HttpOut updArchived = invokePure(artifacts, purePorts, "Record.Update",
                HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                        "{\"title\":\"Alpha Archived Amended\",\"amount\":333.75,\"status\":\"ARCHIVED\",\"expectedVersion\":3}"));
        assertEquals(200, updArchived.status());
        Map<String, Object> archivedBody = Values.asMap(updArchived.body());
        assertEquals(4, Values.asInt(archivedBody.get("version")));
        assertEquals("Alpha Archived Amended", archivedBody.get("title"));

        // Update unknown UUID -> 404, invalid body -> 422, malformed UUID/JSON -> 400
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + missingId, Map.of("id", missingId.toString()), Map.of(),
                                "{\"title\":\"Ghost\",\"amount\":10.0,\"status\":\"DRAFT\",\"expectedVersion\":1}")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + missingId);
        ApiErrorResponse updValidation = assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(),
                                "{\"title\":\"   \",\"amount\":0,\"status\":\"ACTIVE\",\"expectedVersion\":0}")),
                422, "VALIDATION_ERROR", "VALIDATION", "/records/" + id1);
        assertFalse(updValidation.fieldErrors().isEmpty());
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/bad-uuid", Map.of("id", "bad-uuid"), Map.of(),
                                "{\"title\":\"Bad\",\"amount\":10.0,\"status\":\"ACTIVE\",\"expectedVersion\":1}")),
                400, "BAD_REQUEST", "CONTRACT", "/records/bad-uuid");
        assertApiError(invokePure(artifacts, purePorts, "Record.Update",
                        HttpIngress.of("PUT", "/records/" + id1, Map.of("id", id1.toString()), Map.of(), "{bad")),
                400, "BAD_REQUEST", "CONTRACT", "/records/" + id1);

        // 6. Record.Export: "", {}, {"format":"JSON"} -> exact ExportedRecordFile + bytesWritten
        for (String exportBody : List.of("", "{}", "{\"format\":\"JSON\"}")) {
            Instant exportTs = clock.advance(Duration.ofSeconds(1));
            HttpOut expOut = invokePure(artifacts, purePorts, "Record.Export",
                    HttpIngress.of("POST", "/records/" + id1 + "/export", Map.of("id", id1.toString()), Map.of(), exportBody));
            assertEquals(200, expOut.status());
            Map<String, Object> expRes = Values.asMap(expOut.body());
            assertEquals(id1, Values.asUuid(expRes.get("recordId")));
            assertEquals("JSON", expRes.get("format"));
            String expectedFile = "record-" + id1 + ".json";
            assertEquals(expectedFile, expRes.get("fileName"));
            assertEquals(exportTs, Values.asTime(expRes.get("exportedAt")));

            byte[] fileBytes = memFs.readFile(expectedFile).orElseThrow();
            assertEquals(fileBytes.length, Values.asInt(expRes.get("bytesWritten")));

            Map<String, Object> fileDoc = StrictJsonCodec.readMap(new String(fileBytes, StandardCharsets.UTF_8));
            assertEquals(9, fileDoc.size(), "ExportedRecordFile must contain exactly 9 fields");
            assertEquals(id1.toString(), fileDoc.get("id"));
            assertEquals("REC-001", fileDoc.get("code"));
            assertEquals("Alpha Archived Amended", fileDoc.get("title"));
            assertEquals(0, Values.asDec(fileDoc.get("amount")).compareTo(new BigDecimal("333.75")));
            assertEquals("ARCHIVED", fileDoc.get("status"));
            assertEquals(4, Values.asInt(fileDoc.get("version")));
            assertEquals(archivedBody.get("createdAt").toString(), fileDoc.get("createdAt"));
            assertEquals(archivedBody.get("updatedAt").toString(), fileDoc.get("updatedAt"));
            assertEquals(exportTs.toString(), fileDoc.get("exportedAt"));
        }

        // Record.Export: {"format":"XML"} -> 422 VALIDATION_ERROR on format, malformed UUID/JSON -> 400
        ApiErrorResponse xmlErr = assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + id1 + "/export",
                                Map.of("id", id1.toString()), Map.of(), "{\"format\":\"XML\"}")),
                422, "VALIDATION_ERROR", "VALIDATION", "/records/" + id1 + "/export");
        assertTrue(xmlErr.fieldErrors().stream().anyMatch(v -> "format".equals(v.field())));
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/bad-uuid/export",
                                Map.of("id", "bad-uuid"), Map.of(), "{\"format\":\"JSON\"}")),
                400, "BAD_REQUEST", "CONTRACT", "/records/bad-uuid/export");
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + id1 + "/export",
                                Map.of("id", id1.toString()), Map.of(), "{\"format\":")),
                400, "BAD_REQUEST", "CONTRACT", "/records/" + id1 + "/export");

        // Record.Export: unknown UUID -> 404 writing zero files
        Set<String> filesBeforeMissing = memFs.listFiles();
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + missingId + "/export",
                                Map.of("id", missingId.toString()), Map.of(), "{\"format\":\"JSON\"}")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + missingId + "/export");
        assertTrue(memFs.readFile("record-" + missingId + ".json").isEmpty());
        assertEquals(filesBeforeMissing, memFs.listFiles());

        // Record.Export: injected MemFsPort I/O failure -> 503 EXPORT_IO_FAILURE / FS_IO
        String targetExportFile = "record-" + id2 + ".json";
        memFs.addDirectoryObstacle(targetExportFile + "/blocker.txt");
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + id2 + "/export",
                                Map.of("id", id2.toString()), Map.of(), "{\"format\":\"JSON\"}")),
                503, "EXPORT_IO_FAILURE", "FS_IO", "/records/" + id2 + "/export");
        memFs.removeDirectoryObstacle(targetExportFile);

        memFs.setFailAllWrites(true);
        assertApiError(invokePure(artifacts, purePorts, "Record.Export",
                        HttpIngress.of("POST", "/records/" + id2 + "/export",
                                Map.of("id", id2.toString()), Map.of(), "{}")),
                503, "EXPORT_IO_FAILURE", "FS_IO", "/records/" + id2 + "/export");
        memFs.setFailAllWrites(false);

        // 7. Record.Delete: 204 empty body -> GET 404 -> second DELETE 404 -> malformed UUID 400
        HttpOut del1 = invokePure(artifacts, purePorts, "Record.Delete",
                HttpIngress.of("DELETE", "/records/" + id1, Map.of("id", id1.toString()), Map.of(), ""));
        assertEquals(204, del1.status());
        assertNull(del1.body());

        assertApiError(invokePure(artifacts, purePorts, "Record.Get",
                        HttpIngress.of("GET", "/records/" + id1, Map.of("id", id1.toString()), Map.of(), "")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + id1);
        assertApiError(invokePure(artifacts, purePorts, "Record.Delete",
                        HttpIngress.of("DELETE", "/records/" + id1, Map.of("id", id1.toString()), Map.of(), "")),
                404, "RECORD_NOT_FOUND", "NOT_FOUND", "/records/" + id1);
        assertApiError(invokePure(artifacts, purePorts, "Record.Delete",
                        HttpIngress.of("DELETE", "/records/bad-uuid", Map.of("id", "bad-uuid"), Map.of(), "")),
                400, "BAD_REQUEST", "CONTRACT", "/records/bad-uuid");
    }

    @Test
    @SuppressWarnings("unchecked")
    void faultInjectionFlt1bAndFlt2EmitCausalEnvelopesAndReplayUnderFiveMs(@TempDir Path tempDir) throws Exception {
        Path sourcePath = bench01SourcePath();
        String source = loadBench01Source();
        CompiledJvmUnit unit = compiler.compileToJvm("bench01.ros", source);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        Path exportDir = tempDir.resolve("exports");
        String h2Url = "jdbc:h2:mem:m3_faults_" + System.nanoTime()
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

                // --- FLT-1B: Unmapped DB CHECK constraint violation ---
                try (Connection c = jdbcDb.dataSource().getConnection(); Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> '__FLT1_TRIGGER__')");
                }

                HttpResponse<String> flt1Resp;
                try {
                    flt1Resp = sendJson(client, baseUrl + "/records", "POST",
                            "{\"code\":\"FLT1B-01\",\"title\":\"__FLT1_TRIGGER__\",\"amount\":20.0}");
                } finally {
                    try (Connection c = jdbcDb.dataSource().getConnection(); Statement st = c.createStatement()) {
                        st.execute("ALTER TABLE records DROP CONSTRAINT IF EXISTS ck_flt1_forbidden_title");
                    }
                }

                assertEquals(500, flt1Resp.statusCode());
                Map<String, Object> flt1HttpBody = StrictJsonCodec.readMap(flt1Resp.body());
                assertEquals("INTERNAL_ERROR", flt1HttpBody.get("code"));
                assertEquals("INTERNAL", flt1HttpBody.get("category"));
                assertFalse(LEAK_PATTERN.matcher(flt1Resp.body()).find(),
                        "FLT-1B HTTP response leaked internal detail: " + flt1Resp.body());

                assertEquals(1, diagLines.size());
                assertEquals(1, capturedCapsules.size());
                String flt1EnvLine = diagLines.get(0);
                UnifiedDiagnosticEnvelope flt1Env = assertSingleLineEnvelope(
                        flt1EnvLine, "PORT", "DB_CONSTRAINT", "Record.Create#saved");

                ReplayCapsule cap1 = capturedCapsules.get(0);
                String cap1Json = cap1.toJson();
                ReplayCapsule cap1Restored = ReplayCapsule.fromJson(cap1Json);
                ArtifactInvoker createInvoker = artifacts.get("Record.Create");

                // Warm up JIT once, then measure deterministic in-memory replay (< 5 ms)
                ReplayRunner.replay(createInvoker, cap1Restored, unit.dagIndex());
                ReplayResult rr1 = ReplayRunner.replay(createInvoker, cap1Restored, unit.dagIndex());
                assertNotNull(rr1.diagnostic());
                assertEquals(cap1.expectedDiagnostic(), rr1.diagnostic());
                assertEquals(flt1Env, rr1.diagnostic());
                assertTrue(rr1.durationMillis() < 5.0,
                        "FLT-1B ReplayRunner exceeded 5 ms budget: " + rr1.durationMillis() + " ms");

                Path cap1File = tempDir.resolve("flt1b-capsule.json");
                Files.writeString(cap1File, cap1Json, StandardCharsets.UTF_8);
                String cli1Out = runCliReplayExpectSuccess(sourcePath, cap1File);
                UnifiedDiagnosticEnvelope cli1Env = assertSingleLineEnvelope(
                        cli1Out, "PORT", "DB_CONSTRAINT", "Record.Create#saved");
                assertEquals(cap1.expectedDiagnostic(), cli1Env);

                // --- FLT-2: Directory obstacle on atomic export ---
                HttpResponse<String> seedResp = sendJson(client, baseUrl + "/records", "POST",
                        "{\"code\":\"FLT2-01\",\"title\":\"Export Fault Target\",\"amount\":77.70}");
                assertEquals(201, seedResp.statusCode());
                String recordId = String.valueOf(StrictJsonCodec.readMap(seedResp.body()).get("id"));

                Path obstacleDir = exportDir.resolve("record-" + recordId + ".json");
                Path blockerFile = obstacleDir.resolve("blocker.txt");
                Files.createDirectories(obstacleDir);
                Files.writeString(blockerFile, "FLT-2 directory obstacle\n", StandardCharsets.UTF_8);

                HttpResponse<String> flt2Resp;
                try {
                    flt2Resp = sendJson(client, baseUrl + "/records/" + recordId + "/export", "POST",
                            "{\"format\":\"JSON\"}");
                } finally {
                    deleteRecursivelyIfPresent(obstacleDir);
                }

                assertEquals(503, flt2Resp.statusCode());
                Map<String, Object> flt2HttpBody = StrictJsonCodec.readMap(flt2Resp.body());
                assertEquals("EXPORT_IO_FAILURE", flt2HttpBody.get("code"));
                assertEquals("FS_IO", flt2HttpBody.get("category"));
                assertFalse(LEAK_PATTERN.matcher(flt2Resp.body()).find(),
                        "FLT-2 HTTP response leaked internal detail: " + flt2Resp.body());
                assertFalse(flt2Resp.body().contains("exports"), "FLT-2 HTTP response leaked export dir");
                assertFalse(flt2Resp.body().contains(exportDir.toString()), "FLT-2 HTTP response leaked OS path");
                assertZeroTmpFiles(exportDir);

                assertEquals(2, diagLines.size());
                assertEquals(2, capturedCapsules.size());
                String flt2EnvLine = diagLines.get(1);
                UnifiedDiagnosticEnvelope flt2Env = assertSingleLineEnvelope(
                        flt2EnvLine, "PORT", "FS_IO", "Record.Export#bytesWritten");

                ReplayCapsule cap2 = capturedCapsules.get(1);
                String cap2Json = cap2.toJson();
                ReplayCapsule cap2Restored = ReplayCapsule.fromJson(cap2Json);
                ArtifactInvoker exportInvoker = artifacts.get("Record.Export");

                // Warm up JIT once, then measure deterministic in-memory replay (< 5 ms)
                ReplayRunner.replay(exportInvoker, cap2Restored, unit.dagIndex());
                ReplayResult rr2 = ReplayRunner.replay(exportInvoker, cap2Restored, unit.dagIndex());
                assertNotNull(rr2.diagnostic());
                assertEquals(cap2.expectedDiagnostic(), rr2.diagnostic());
                assertEquals(flt2Env, rr2.diagnostic());
                assertTrue(rr2.durationMillis() < 5.0,
                        "FLT-2 ReplayRunner exceeded 5 ms budget: " + rr2.durationMillis() + " ms");

                Path cap2File = tempDir.resolve("flt2-capsule.json");
                Files.writeString(cap2File, cap2Json, StandardCharsets.UTF_8);
                String cli2Out = runCliReplayExpectSuccess(sourcePath, cap2File);
                UnifiedDiagnosticEnvelope cli2Env = assertSingleLineEnvelope(
                        cli2Out, "PORT", "FS_IO", "Record.Export#bytesWritten");
                assertEquals(cap2.expectedDiagnostic(), cli2Env);

                // Verify clean recovery after removing obstacle
                HttpResponse<String> recoveredExport = sendJson(client, baseUrl + "/records/" + recordId + "/export", "POST",
                        "{\"format\":\"JSON\"}");
                assertEquals(200, recoveredExport.statusCode());
                assertTrue(Files.isRegularFile(obstacleDir));
                assertZeroTmpFiles(exportDir);

                System.out.printf(java.util.Locale.ROOT,
                        "[M3-REPLAY] flt1b_ms=%.3f flt2_ms=%.3f%n",
                        rr1.durationMillis(), rr2.durationMillis());
                System.out.println("[M3-ENV-FLT1B] " + flt1EnvLine);
                System.out.println("[M3-ENV-FLT2] " + flt2EnvLine);
            }
        }
    }

    @Test
    void bytecodeCapabilityIsolationJavapAndCanonicalFormatGatesPass(@TempDir Path tempDir) throws Exception {
        String source = loadBench01Source();
        assertEquals(compiler.format(source), source,
                "examples/bench-01-rosetta/src/bench01.ros must already be in canonical format");

        CompiledJvmUnit unit = compiler.compileToJvm("bench01.ros", source);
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

        // Verify packaged jar passes java -Xverify:all and zero Virtual Thread pinning
        Path tempJar = tempDir.resolve("bench01-verify.jar");
        compiler.compileToJar("bench01.ros", source, tempJar);
        Process verifyProc = new ProcessBuilder(
                javaTool, "-Xverify:all", "-Djdk.tracePinnedThreads=full", "-jar", tempJar.toString(), "--verify"
        ).redirectErrorStream(true).start();
        String verifyOut = new String(verifyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, verifyProc.waitFor(), "java -Xverify:all failed:\n" + verifyOut);
        assertTrue(verifyOut.contains("ROSETTA_VERIFY_OK:bench_01_rosetta"), "Unexpected verify output: " + verifyOut);
        assertFalse(verifyOut.contains("onPinned"), "Virtual thread pinning detected:\n" + verifyOut);

        // Also verify pre-built examples/bench-01-rosetta/build/bench-01-rosetta.jar if present
        Path distJar = resolveRepoRoot().resolve("examples").resolve("bench-01-rosetta").resolve("build").resolve("bench-01-rosetta.jar");
        if (Files.isRegularFile(distJar)) {
            Process distVerify = new ProcessBuilder(
                    javaTool, "-Xverify:all", "-Djdk.tracePinnedThreads=full", "-jar", distJar.toString(), "--verify"
            ).redirectErrorStream(true).start();
            String distOut = new String(distVerify.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, distVerify.waitFor(), "dist jar java -Xverify:all failed:\n" + distOut);
            assertTrue(distOut.contains("ROSETTA_VERIFY_OK:bench_01_rosetta"), "Unexpected dist verify output: " + distOut);
            assertFalse(distOut.contains("onPinned"), "Virtual thread pinning detected in dist jar:\n" + distOut);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void deterministicSimulationTestingReplaysBench01FaultsIdenticallyFrom64BitSeed() throws Exception {
        String source = loadBench01Source();
        CompiledJvmUnit unit = compiler.compileToJvm("bench01.ros", source);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        long seed = 0xB301_CA5E_2026L;
        List<String> run1 = executeSeededDstRun(seed, unit, artifacts);
        List<String> run2 = executeSeededDstRun(seed, unit, artifacts);

        assertEquals(run1, run2, "DST simulation on bench01.ros must be 100% deterministic for fixed seed");
        assertTrue(run1.stream().anyMatch(s -> s.startsWith("FAULT:500:")),
                "Seeded DST must capture and replay >= 1 DB_CONNECTIVITY fault");
    }

    private static List<String> executeSeededDstRun(
            long seed,
            CompiledJvmUnit unit,
            Map<String, ArtifactInvoker> artifacts
    ) {
        FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-24T08:00:00Z"), Duration.ofSeconds(1));
        MemDbPort db = MemDbPort.forBench01();
        db.configureSeededFaults(seed, 0.25);
        EvidenceVector ports = EvidenceVector.builder()
                .http(new MemHttpPort(clock))
                .db(db)
                .fs(new MemFsPort())
                .clock(clock)
                .id(new SeqUuidPort(seed))
                .hash(JvmSha256Port.INSTANCE)
                .build();
        SplittableRandom rng = new SplittableRandom(seed);
        ArtifactInvoker createInvoker = artifacts.get("Record.Create");

        List<String> log = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
            EvidenceVector reqPorts = TracingPorts.wrap(
                    ports.withHttp(ports.http().withRequestContext("/records", clock)), trace);
            String code = "DST-" + (i % 5);
            HttpIngress ingress = HttpIngress.of("POST", "/records", Map.of(), Map.of(),
                    "{\"code\":\"" + code + "\",\"title\":\"DST Record " + i + "\",\"amount\":" + (10 + rng.nextInt(100)) + "}");
            HttpOut out = (HttpOut) createInvoker.invoke(reqPorts, trace, ingress);
            if (out.status() >= 500) {
                ReplayCapsule cap = ReplayCapsuleRecorder.recordFault(
                        "Record.Create", unit.dagIndex().artifact("Record.Create").artifactHash(),
                        seed, ingress, trace, unit.dagIndex(), null);
                ReplayResult rr = ReplayRunner.replay(createInvoker, cap, unit.dagIndex());
                assertEquals(cap.expectedDiagnostic(), rr.diagnostic());
                log.add("FAULT:" + out.status() + ":" + cap.capsuleId() + ":" + rr.diagnostic().code());
            } else {
                log.add("OK:" + out.status() + ":" + code);
            }
        }
        return log;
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
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".tmp"))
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
