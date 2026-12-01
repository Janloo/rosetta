package dev.rosetta.compiler.backend.jvm;

import dev.rosetta.compiler.RosettaCompiler;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.ReplayRunner.ReplayResult;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JvmBytecodeVerifyAndSmokeTest {

    private static final String CRUD_EXPORT_SERVICE_ROS = """
            module crud_export_service

            schema RecordStatus = enum[DRAFT, ACTIVE, ARCHIVED]

            @table("records")
            schema RecordItem {
              @pk id: uuid,
              @unique("uq_records_code") code: str(1..32, ~"^[A-Za-z0-9._-]+$"),
              title: str(1..120, ~"^.*\\\\S.*$"),
              amount: dec(>0),
              status: RecordStatus,
              version: int(>=1) = 1,
              createdAt: time,
              updatedAt: time
            }

            schema CreateReq = pick[RecordItem, code, title, amount]

            schema UpdateReq = extend[pick[RecordItem, title, amount, status], {expectedVersion: int(>=1)}]

            schema ListQuery {
              status: opt[RecordStatus],
              page: int(>=0) = 0,
              size: int(1..100) = 20
            }

            artifact Record.Create [Http, Db, Clock, Id] -> HttpOut {
              on http POST "/records"
              body = Http.bind[CreateReq]("body")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              id = Id.uuid()
              now = Clock.now()
              row = {id: id, code: body.code, title: body.title, amount: body.amount, status: DRAFT, version: 1, createdAt: now, updatedAt: now}
              saved = Db.insert[RecordItem]("records", row)
                | Unique(constraint) -> Http.fail(409, "DUPLICATE_CODE", constraint)
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              emit Http.reply(201, saved)
            }

            artifact Record.Get [Http, Db] -> HttpOut {
              on http GET "/records/{id}"
              id = Http.bind[uuid]("path.id")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              found = Db.get[RecordItem]("records", id)
                | NotFound -> Http.fail(404, "RECORD_NOT_FOUND", "Not found")
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              emit Http.reply(200, found)
            }

            artifact Record.List [Http, Db] -> HttpOut {
              on http GET "/records"
              q = Http.bind[ListQuery]("query")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              pageOut = Db.queryPage[RecordItem]("records", {status: q.status}, q.page, q.size)
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              emit Http.reply(200, pageOut)
            }

            artifact Record.UpdateTx [Http, Db, Clock] -> HttpOut {
              on http PUT "/records/{id}"
              id = Http.bind[uuid]("path.id")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              body = Http.bind[UpdateReq]("body")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              now = Clock.now()
              tx = Db.txBegin()
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              upd = Db.updateOptimistic[RecordItem](tx, "records", id, body.expectedVersion, {title: body.title, amount: body.amount, status: body.status, updatedAt: now})
                | NotFound -> Http.fail(404, "RECORD_NOT_FOUND", "Not found")
                | Conflict(actualVer) -> Http.fail(409, "OPTIMISTIC_LOCK_CONFLICT", actualVer)
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              ok = Db.txCommit(tx)
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              emit Http.reply(200, upd)
            }

            artifact Record.Delete [Http, Db] -> HttpOut {
              on http DELETE "/records/{id}"
              id = Http.bind[uuid]("path.id")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              del = Db.deleteById("records", id)
                | NotFound -> Http.fail(404, "RECORD_NOT_FOUND", "Not found")
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              emit Http.empty(204)
            }

            artifact Calc.Bonus [] -> dec {
              on call(amount: dec, vip: bool)
              bonus = if vip || amount >= 100.0 then amount * 0.1 else 0.0
              emit bonus
            }
            """;

    private static String readMinimalService() throws IOException {
        try (InputStream in = JvmBytecodeVerifyAndSmokeTest.class.getResourceAsStream("/fixtures/valid/minimal_service.ros")) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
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
    void capabilityVerifierRejectsRogueClassUsingJavaIoFileAndSystemExit() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "rosetta/rogue/BadArtifact", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "sneak", "()V", null, null);
        mv.visitCode();
        mv.visitTypeInsn(Opcodes.NEW, "java/io/File");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("/etc/passwd");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "exit", "(I)V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        byte[] rogueBytes = cw.toByteArray();
        RosettaCompileException ex = assertThrows(
                RosettaCompileException.class,
                () -> CapabilityBytecodeVerifier.verifyClass(rogueBytes)
        );
        assertEquals("CAPABILITY_DENIED", ex.primaryDiagnostic().code());
    }

    @Test
    void compilesMinimalServiceJarPassesJavapV65AndJavaXverifyAll(@TempDir Path tempDir) throws Exception {
        RosettaCompiler compiler = new RosettaCompiler();
        String minimalSrc = readMinimalService();

        Path jarPath = tempDir.resolve("minimal-service.jar");
        CompiledJvmUnit unit = compiler.compileToJar("minimal_service.ros", minimalSrc, jarPath);
        assertTrue(Files.exists(jarPath));
        assertTrue(Files.size(jarPath) > 10_000L);

        // Write one Artifact .class to disk and inspect with external javap -v
        String createClsRel = unit.artifactClassBinaryNames().get("Item.Create").replace('.', '/') + ".class";
        Path sampleClassFile = tempDir.resolve("Artifact_Item_Create.class");
        Files.write(sampleClassFile, Objects.requireNonNull(unit.classFiles().get(createClsRel)));

        Process javapProc = new ProcessBuilder(resolveJdkTool("javap"), "-v", "-p", sampleClassFile.toString())
                .redirectErrorStream(true)
                .start();
        String javapOut = new String(javapProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, javapProc.waitFor(), "javap failed:\n" + javapOut);
        assertTrue(javapOut.contains("major version: 65"), "Expected JVM 21 major version 65:\n" + javapOut);
        assertFalse(javapOut.contains("dev/rosetta/compiler"), "Emitted bytecode must never reference compiler classes");

        // Run external java -Xverify:all -Djdk.tracePinnedThreads=full -jar minimal-service.jar --verify
        Process verifyProc = new ProcessBuilder(
                resolveJdkTool("java"),
                "-Xverify:all",
                "-Djdk.tracePinnedThreads=full",
                "-jar",
                jarPath.toString(),
                "--verify"
        ).redirectErrorStream(true).start();
        String verifyOut = new String(verifyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, verifyProc.waitFor(), "java -Xverify:all failed:\n" + verifyOut);
        assertTrue(verifyOut.contains("ROSETTA_VERIFY_OK:minimal_service"), "Unexpected verify output:\n" + verifyOut);
        assertFalse(verifyOut.contains("onPinned"), "Detected Virtual Thread pinning:\n" + verifyOut);
    }

    @Test
    @SuppressWarnings("unchecked")
    void executesCompiledBytecodeAgainstTestPureInUnder200Ms() throws Exception {
        RosettaCompiler compiler = new RosettaCompiler();
        CompiledJvmUnit unit = compiler.compileToJvm("crud_export_service.ros", CRUD_EXPORT_SERVICE_ROS);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());

        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        EvidenceVector purePorts = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        long startNs = System.nanoTime();
        ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
        EvidenceVector traced = TracingPorts.wrap(purePorts, trace);

        HttpOut created = (HttpOut) artifacts.get("Record.Create").invoke(
                traced,
                trace,
                new HttpIngress("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"PURE-01\",\"title\":\"Pure Memory Item\",\"amount\":150.50}", Map.of())
        );
        assertEquals(201, created.status());
        Map<String, Object> createdBody = Values.asMap(created.body());
        String id = Values.asUuid(createdBody.get("id")).toString();

        // Duplicate code -> 409
        HttpOut dup = (HttpOut) artifacts.get("Record.Create").invoke(
                traced,
                new ExecutionTraceBuffer(),
                new HttpIngress("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"PURE-01\",\"title\":\"Dup\",\"amount\":10.0}", Map.of())
        );
        assertEquals(409, dup.status());

        // Transactional optimistic update -> 200 (version 2)
        HttpOut updated = (HttpOut) artifacts.get("Record.UpdateTx").invoke(
                traced,
                new ExecutionTraceBuffer(),
                new HttpIngress("PUT", "/records/" + id, Map.of("id", id), Map.of(),
                        "{\"title\":\"Updated Title\",\"amount\":200.00,\"status\":\"ACTIVE\",\"expectedVersion\":1}", Map.of())
        );
        assertEquals(200, updated.status());
        assertEquals(2, Values.asInt(Values.asMap(updated.body()).get("version")));

        // Stale optimistic lock -> 409
        HttpOut stale = (HttpOut) artifacts.get("Record.UpdateTx").invoke(
                traced,
                new ExecutionTraceBuffer(),
                new HttpIngress("PUT", "/records/" + id, Map.of("id", id), Map.of(),
                        "{\"title\":\"Stale\",\"amount\":210.00,\"status\":\"ACTIVE\",\"expectedVersion\":1}", Map.of())
        );
        assertEquals(409, stale.status());

        // Paginated query -> 1 ACTIVE item
        HttpOut listed = (HttpOut) artifacts.get("Record.List").invoke(
                traced,
                new ExecutionTraceBuffer(),
                new HttpIngress("GET", "/records", Map.of(), Map.of("status", "ACTIVE", "page", "0", "size", "10"), "", Map.of())
        );
        assertEquals(200, listed.status());

        // Direct CallTrigger invocation
        Object bonus = artifacts.get("Calc.Bonus").invoke(traced, new ExecutionTraceBuffer(), new Object[]{250, false});
        assertEquals(0, Values.asDec(bonus).compareTo(new java.math.BigDecimal("25.0")));

        // Delete -> 204, then Get -> 404
        HttpOut deleted = (HttpOut) artifacts.get("Record.Delete").invoke(
                traced,
                new ExecutionTraceBuffer(),
                new HttpIngress("DELETE", "/records/" + id, Map.of("id", id), Map.of(), "", Map.of())
        );
        assertEquals(204, deleted.status());

        HttpOut afterDel = (HttpOut) artifacts.get("Record.Get").invoke(
                traced,
                new ExecutionTraceBuffer(),
                new HttpIngress("GET", "/records/" + id, Map.of("id", id), Map.of(), "", Map.of())
        );
        assertEquals(404, afterDel.status());

        double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
        assertTrue(elapsedMs < 200.0, "Pure in-memory TestPure suite took " + elapsedMs + " ms (limit < 200 ms)");
    }

    @Test
    void executesFullHttpJdbcNioFsAndReplaysFaultCapsuleInUnder5Ms(@TempDir Path tempDir) throws Exception {
        RosettaCompiler compiler = new RosettaCompiler();
        String minimalSrc = readMinimalService();
        CompiledJvmUnit unit = compiler.compileToJvm("minimal_service.ros", minimalSrc);
        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());

        Path exportDir = tempDir.resolve("exports");
        String h2Url = "jdbc:h2:mem:m2_smoke_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";

        List<String> diagLines = new CopyOnWriteArrayList<>();
        List<ReplayCapsule> capturedCapsules = new CopyOnWriteArrayList<>();

        try (JdbcDbPort jdbcDb = JdbcDbPort.create(h2Url, "sa", "", unit.ddlSql())) {
            NioFsPort nioFs = new NioFsPort(exportDir);
            ExtPortAdapter renderExt = ExtPortAdapter.builder("maven:org.example:item-render:1.0.0")
                    .op("serializeItem", args -> StrictJsonCodec.writeString(Map.of(
                            "item", args.get(0),
                            "format", args.get(1),
                            "exportedAt", args.get(2)
                    )))
                    .build();

            EvidenceVector prodPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort(ClockPort.system()))
                    .db(jdbcDb)
                    .fs(nioFs)
                    .clock(ClockPort.system())
                    .id(IdPort.random())
                    .hash(HashPort.sha256())
                    .ext("RenderLib", renderExt)
                    .build();

            @SuppressWarnings("unchecked")
            Map<String, ArtifactInvoker> artifacts =
                    (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

            LoomHttpServer.Builder sb = LoomHttpServer.builder(prodPorts)
                    .port(0)
                    .dagIndex(unit.dagIndex())
                    .diagnosticSink(diagLines::add)
                    .capsuleSink(capturedCapsules::add)
                    .route("GET", "/health", "Health.Check",
                            unit.dagIndex().artifact("Health.Check").artifactHash(), artifacts.get("Health.Check"))
                    .route("POST", "/items", "Item.Create",
                            unit.dagIndex().artifact("Item.Create").artifactHash(), artifacts.get("Item.Create"))
                    .route("PUT", "/items/{id}", "Item.Update",
                            unit.dagIndex().artifact("Item.Update").artifactHash(), artifacts.get("Item.Update"))
                    .route("POST", "/items/{id}/export", "Item.Export",
                            unit.dagIndex().artifact("Item.Export").artifactHash(), artifacts.get("Item.Export"));

            try (LoomHttpServer server = sb.build().start()) {
                HttpClient client = HttpClient.newHttpClient();
                String baseUrl = "http://127.0.0.1:" + server.boundPort();

                // 1. GET /health -> 200
                HttpResponse<String> health = send(client, baseUrl + "/health", "GET", null);
                assertEquals(200, health.statusCode());
                assertTrue(health.body().contains("\"UP\""));

                // 2. POST /items -> 201 (with @pii ownerEmail & @secret webhookToken omitted from view!)
                String createJson = """
                        {"code":"ITM-100","title":"Alpha Sensor","amount":99.95,"ownerEmail":"alice@example.org","webhookToken":"secret-webhook-token-1234"}
                        """;
                HttpResponse<String> createResp = send(client, baseUrl + "/items", "POST", createJson);
                assertEquals(201, createResp.statusCode());
                assertFalse(createResp.body().contains("secret-webhook-token-1234"), "@secret must be omitted from ItemView");
                String itemId = String.valueOf(StrictJsonCodec.readMap(createResp.body()).get("id"));

                // 3. Exporting DRAFT item -> 409 domain guard
                HttpResponse<String> draftExport = send(client, baseUrl + "/items/" + itemId + "/export", "POST", "");
                assertEquals(409, draftExport.statusCode());
                assertTrue(draftExport.body().contains("DRAFT_EXPORT_BLOCKED"));

                // 4. PUT /items/{id} -> 200 (transition to ACTIVE)
                String updateJson = """
                        {"title":"Alpha Sensor Active","amount":120.00,"status":"ACTIVE","expectedVersion":1}
                        """;
                HttpResponse<String> updResp = send(client, baseUrl + "/items/" + itemId, "PUT", updateJson);
                assertEquals(200, updResp.statusCode());

                // 5. POST /items/{id}/export -> 200 + atomic file on disk
                HttpResponse<String> okExport = send(client, baseUrl + "/items/" + itemId + "/export", "POST", "{\"format\":\"JSON\"}");
                assertEquals(200, okExport.statusCode());
                Path exportedFile = exportDir.resolve("item-ITM-100.json");
                assertTrue(Files.isRegularFile(exportedFile));

                // 6. Inject real filesystem directory obstacle at item-ITM-100.csv -> 503 + ReplayCapsule!
                Path obstacleDir = exportDir.resolve("item-ITM-100.csv");
                Files.createDirectories(obstacleDir);
                Files.writeString(obstacleDir.resolve("keep.txt"), "lock", StandardCharsets.UTF_8);

                HttpResponse<String> faultExport = send(
                        client, baseUrl + "/items/" + itemId + "/export", "POST", "{\"format\":\"CSV\"}");
                assertEquals(503, faultExport.statusCode());
                // Dual-Channel Error Hygiene: Channel-A response must NOT leak OS paths or stack traces
                assertFalse(faultExport.body().contains("Exception"));
                assertFalse(faultExport.body().contains("exports"));

                assertEquals(1, capturedCapsules.size());
                ReplayCapsule capsule = capturedCapsules.get(0);
                assertEquals("Item.Export", capsule.artifact());
                assertEquals("bytesWritten", capsule.originNode());
                assertEquals("PORT", capsule.expectedDiagnostic().stage());
                assertEquals("FS_IO", capsule.expectedDiagnostic().code());
                // Verify GDPR scrubbing on @pii email and @secret webhookToken inside ReplayCapsule JSON!
                String capsuleJson = capsule.toJson();
                assertFalse(capsuleJson.contains("alice@example.org"), "ReplayCapsule must pseudonymize @pii email");
                assertFalse(capsuleJson.contains("secret-webhook-token-1234"), "ReplayCapsule must redact @secret token");

                // Warm up JIT once, then measure pure in-memory ReplayRunner (< 5 ms!)
                ArtifactInvoker exportInvoker = artifacts.get("Item.Export");
                ReplayCapsule deserialized = ReplayCapsule.fromJson(capsuleJson);
                ReplayRunner.replay(exportInvoker, deserialized, unit.dagIndex());

                ReplayResult replayRes = ReplayRunner.replay(exportInvoker, deserialized, unit.dagIndex());
                assertNotNull(replayRes.diagnostic());
                assertEquals(capsule.expectedDiagnostic().stage(), replayRes.diagnostic().stage());
                assertEquals(capsule.expectedDiagnostic().code(), replayRes.diagnostic().code());
                assertEquals(capsule.expectedDiagnostic().origin(), replayRes.diagnostic().origin());
                assertTrue(replayRes.durationMillis() < 5.0,
                        "ReplayCapsule reproduction exceeded 5 ms budget: " + replayRes.durationMillis() + " ms");

                // Verify RosettaCli check, fmt, patch, compile, and replay commands end-to-end
                Path rosFile = tempDir.resolve("minimal_service.ros");
                Files.writeString(rosFile, minimalSrc, StandardCharsets.UTF_8);
                Path capFile = tempDir.resolve("fault-capsule.json");
                Files.writeString(capFile, capsuleJson, StandardCharsets.UTF_8);

                ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
                ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
                int checkExit = RosettaCli.run(
                        new String[]{"check", rosFile.toString()},
                        new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                        new PrintStream(cliErr, true, StandardCharsets.UTF_8)
                );
                assertEquals(0, checkExit);
                assertTrue(cliOut.toString(StandardCharsets.UTF_8).contains("\"status\":\"OK\""));

                cliOut.reset();
                int replayExit = RosettaCli.run(
                        new String[]{"replay", rosFile.toString(), capFile.toString()},
                        new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                        new PrintStream(cliErr, true, StandardCharsets.UTF_8)
                );
                assertEquals(0, replayExit);
                assertTrue(cliOut.toString(StandardCharsets.UTF_8).contains("\"code\":\"FS_IO\""));
            }
        }
    }

    private static HttpResponse<String> send(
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
}
