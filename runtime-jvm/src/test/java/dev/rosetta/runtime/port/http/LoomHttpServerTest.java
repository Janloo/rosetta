package dev.rosetta.runtime.port.http;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.diag.DagIndex;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.fs.NioFsPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import dev.rosetta.runtime.support.Bench01TestArtifacts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class LoomHttpServerTest {

    @TempDir
    Path tempDir;

    private JdbcDbPort db;
    private NioFsPort fs;
    private LoomHttpServer server;
    private HttpClient client;
    private String baseUrl;
    private final List<String> emittedDiagnostics = new CopyOnWriteArrayList<>();
    private final List<ReplayCapsule> emittedCapsules = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        String ddl = Files.readString(
                Path.of("..", "benchmarks", "bench-01-terminals", "spec", "schema.sql"),
                StandardCharsets.UTF_8
        );
        String url = "jdbc:h2:mem:http_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1";
        db = JdbcDbPort.create(url, "sa", "", ddl);
        fs = new NioFsPort(tempDir.resolve("exports"));

        FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-24T10:00:00Z"));
        SeqUuidPort ids = new SeqUuidPort(42L);

        EvidenceVector ports = EvidenceVector.builder()
                .http(new StandardHttpPort(clock))
                .db(db)
                .fs(fs)
                .clock(clock)
                .id(ids)
                .hash(HashPort.sha256())
                .build();

        server = LoomHttpServer.builder(ports)
                .port(0)
                .route("POST", "/records", "Record.Create", "h:create", Bench01TestArtifacts.createRecord())
                .route("GET", "/records", "Record.List", "h:list", Bench01TestArtifacts.listRecords())
                .route("GET", "/records/{id}", "Record.Get", "h:get", Bench01TestArtifacts.getRecordById())
                .route("PUT", "/records/{id}", "Record.Update", "h:upd", Bench01TestArtifacts.updateRecord())
                .route("DELETE", "/records/{id}", "Record.Delete", "h:del", Bench01TestArtifacts.deleteRecord())
                .route("POST", "/records/{id}/export", "Record.Export", "h:exp", Bench01TestArtifacts.exportRecord())
                .route("GET", "/boom", "System.Boom", "h:boom", (p, t, in) -> {
                    t.enterNode("explode", 1);
                    throw new IllegalStateException("SELECT * FROM secret_table WHERE path='C:\\secret'");
                })
                .diagnosticSink(emittedDiagnostics::add)
                .capsuleSink(emittedCapsules::add)
                .build()
                .start();

        client = HttpClient.newHttpClient();
        baseUrl = "http://127.0.0.1:" + server.boundPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        if (db != null) {
            db.close();
        }
    }

    @Test
    void happyPath201LocationHeaderExportBindOptAnd204EmptyBody() throws Exception {
        HttpResponse<String> health = send("GET", "/health", null);
        assertEquals(200, health.statusCode());
        assertEquals("UP", StrictJsonCodec.readTree(health.body()).get("status").asText());

        HttpResponse<String> create = send("POST", "/records",
                "{\"code\":\"REC-01\",\"title\":\"Alpha Record\",\"amount\":19.95}");
        assertEquals(201, create.statusCode());
        JsonNode createdJson = StrictJsonCodec.readTree(create.body());
        String id = createdJson.get("id").asText();
        assertEquals("/records/" + id, create.headers().firstValue("Location").orElse(""));
        assertTrue(createdJson.get("amount").isNumber());
        assertEquals(0, createdJson.get("amount").decimalValue().compareTo(new java.math.BigDecimal("19.95")));

        // Export with empty body "" applies default format = "JSON"
        HttpResponse<String> expEmpty = send("POST", "/records/" + id + "/export", "");
        assertEquals(200, expEmpty.statusCode());
        assertEquals("JSON", StrictJsonCodec.readTree(expEmpty.body()).get("format").asText());

        // Export with "{}" also applies default format = "JSON"
        HttpResponse<String> expBraces = send("POST", "/records/" + id + "/export", "{}");
        assertEquals(200, expBraces.statusCode());

        // Delete -> 204 with strictly empty body
        HttpResponse<String> deleted = send("DELETE", "/records/" + id, null);
        assertEquals(204, deleted.statusCode());
        assertEquals("", deleted.body());

        // Zero diagnostics emitted for 2xx responses
        assertTrue(emittedDiagnostics.isEmpty());
    }

    @Test
    void strictContract400And422ZeroCoercionAnd64KiBBodyGuard() throws Exception {
        // 400: Malformed JSON, non-object JSON, bad UUID, non-integer query, bad query enum
        assertError(send("POST", "/records", "{truncated"), 400, "BAD_REQUEST", "CONTRACT", false);
        assertError(send("POST", "/records", "[1,2,3]"), 400, "BAD_REQUEST", "CONTRACT", false);
        assertError(send("GET", "/records/not-a-valid-uuid", null), 400, "BAD_REQUEST", "CONTRACT", false);
        assertError(send("GET", "/records?page=abc", null), 400, "BAD_REQUEST", "CONTRACT", false);
        assertError(send("GET", "/records?status=BOGUS", null), 400, "BAD_REQUEST", "CONTRACT", false);

        // 422: additionalProperties: false -> unknown key rejected
        assertError(send("POST", "/records",
                        "{\"code\":\"R1\",\"title\":\"Ok\",\"amount\":10,\"sneaky\":true}"),
                422, "VALIDATION_ERROR", "VALIDATION", true);

        // 422: Zero type coercion ("10" string where dec expected; 1.5 float where int expected)
        assertError(send("POST", "/records",
                        "{\"code\":\"R1\",\"title\":\"Ok\",\"amount\":\"10\"}"),
                422, "VALIDATION_ERROR", "VALIDATION", true);

        String dummyId = "00000000-0000-4000-8000-000000000099";
        assertError(send("PUT", "/records/" + dummyId,
                        "{\"title\":\"Ok\",\"amount\":10,\"status\":\"ACTIVE\",\"expectedVersion\":1.5}"),
                422, "VALIDATION_ERROR", "VALIDATION", true);

        // 422: Unsupported export format in body ("XML")
        assertError(send("POST", "/records/" + dummyId + "/export", "{\"format\":\"XML\"}"),
                422, "VALIDATION_ERROR", "VALIDATION", true);

        // 422: Query range bounds (page < 0, size < 1, size > 100)
        assertError(send("GET", "/records?page=-1", null), 422, "VALIDATION_ERROR", "VALIDATION", true);
        assertError(send("GET", "/records?size=0", null), 422, "VALIDATION_ERROR", "VALIDATION", true);
        assertError(send("GET", "/records?size=101", null), 422, "VALIDATION_ERROR", "VALIDATION", true);

        // > 64 KiB body limit rejected cleanly
        String hugePayload = "{\"code\":\"R1\",\"title\":\"" + "X".repeat(70_000) + "\",\"amount\":1}";
        HttpResponse<String> tooLarge = send("POST", "/records", hugePayload);
        assertEquals(413, tooLarge.statusCode());
        assertNotLeak(tooLarge.body());

        // 404 unknown route & 405 disallowed HTTP method
        assertError(send("GET", "/unknown/route", null), 404, "RECORD_NOT_FOUND", "NOT_FOUND", false);
        HttpResponse<String> wrongMethod = send("PATCH", "/records", "{}");
        assertEquals(405, wrongMethod.statusCode());
        assertTrue(wrongMethod.headers().firstValue("Allow").orElse("").contains("POST"));

        // Zero diagnostics emitted for client 4xx errors
        assertTrue(emittedDiagnostics.isEmpty());
    }

    @Test
    void dualChannelErrorHygieneOn500And503EmitsSingleLineDiagnosticWithoutLeakingToHttp() throws Exception {
        HttpResponse<String> created = send("POST", "/records",
                "{\"code\":\"EXP-503\",\"title\":\"Export Obstacle\",\"amount\":25.00}");
        assertEquals(201, created.statusCode());
        String id = StrictJsonCodec.readTree(created.body()).get("id").asText();

        // Trigger FLT-2 503 via directory obstacle
        Path obstacle = fs.rootDir().resolve("record-" + id + ".json");
        Files.createDirectories(obstacle);
        Files.writeString(obstacle.resolve("blocker.txt"), "block", StandardCharsets.UTF_8);

        HttpResponse<String> exp503 = send("POST", "/records/" + id + "/export", "{}");
        assertError(exp503, 503, "EXPORT_IO_FAILURE", "FS_IO", false);

        // Trigger FLT-1 500 via unmapped DB CHECK constraint
        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> 'FORBIDDEN')");
        }
        HttpResponse<String> db500 = send("POST", "/records",
                "{\"code\":\"FLT1-500\",\"title\":\"FORBIDDEN\",\"amount\":20.00}");
        assertError(db500, 500, "INTERNAL_ERROR", "INTERNAL", false);
        assertFalse(db500.body().contains("ck_flt1_forbidden_title"), "Constraint name must never leak to HTTP");

        // Trigger unhandled runtime exception 500
        HttpResponse<String> boom500 = send("GET", "/boom", null);
        assertError(boom500, 500, "INTERNAL_ERROR", "INTERNAL", false);
        assertFalse(boom500.body().contains("secret_table"));

        // Verify exact 3 single-line 8-key UnifiedDiagnosticEnvelopes on internal sink
        assertEquals(3, emittedDiagnostics.size());
        assertEquals(3, emittedCapsules.size());
        for (String line : emittedDiagnostics) {
            assertFalse(line.contains("\n") || line.contains("\r"), "Diagnostic must be single-line JSON");
            JsonNode envNode = StrictJsonCodec.readTree(line);
            assertEquals(8, envNode.size());
            UnifiedDiagnosticEnvelope parsed = UnifiedDiagnosticEnvelope.fromJson(line);
            assertNotNull(parsed.cap());
            assertTrue(parsed.cap().startsWith("cap:"));
        }
        assertEquals("FS_IO", UnifiedDiagnosticEnvelope.fromJson(emittedDiagnostics.get(0)).code());
        assertEquals("DB_CONSTRAINT", UnifiedDiagnosticEnvelope.fromJson(emittedDiagnostics.get(1)).code());
        assertEquals("BUG_INTERNAL", UnifiedDiagnosticEnvelope.fromJson(emittedDiagnostics.get(2)).code());
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(baseUrl + path));
        if (body == null) {
            req.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            req.header("Content-Type", "application/json");
            req.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void assertError(
            HttpResponse<String> resp,
            int expectedStatus,
            String expectedCode,
            String expectedCategory,
            boolean expectViolations
    ) {
        assertEquals(expectedStatus, resp.statusCode(), () -> "Body: " + resp.body());
        assertNotLeak(resp.body());
        JsonNode json = StrictJsonCodec.readTree(resp.body());
        assertEquals(6, json.size(), "ApiErrorResponse must have exact 6 properties");
        assertEquals(expectedCode, json.get("code").asText());
        assertEquals(expectedCategory, json.get("category").asText());
        assertTrue(json.get("message").asText().length() >= 1);
        assertTrue(json.get("path").asText().startsWith("/"));
        assertNotNull(Instant.parse(json.get("timestamp").asText()));
        if (expectViolations) {
            assertTrue(json.get("fieldErrors").isArray() && !json.get("fieldErrors").isEmpty());
        } else {
            assertTrue(json.get("fieldErrors").isArray());
        }
    }

    private static void assertNotLeak(String body) {
        assertFalse(body.contains("Exception"), "Leaked Exception class in body: " + body);
        assertFalse(body.contains("\tat "), "Leaked stack trace in body: " + body);
        assertFalse(body.contains("SELECT "), "Leaked SQL in body: " + body);
        assertFalse(body.contains("INSERT "), "Leaked SQL in body: " + body);
        assertFalse(body.contains("causal_slice") || body.contains("\"slice\""), "Leaked internal diagnostic: " + body);
    }
}
