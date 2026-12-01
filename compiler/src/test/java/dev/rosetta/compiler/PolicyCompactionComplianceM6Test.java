package dev.rosetta.compiler;

import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.ReplayRunner.ReplayResult;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.auth.JwtAuthPort;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.fs.NioFsPort;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.LoomHttpServer;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.MemFsPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Milestone M6 verification of Rosetta v0.2 Error-Policy Compaction ({@code policy}, {@code use policy},
 * {@code | @Policy(...)}, {@code serve *}), Maranget static totality, GDPR {@code SENSITIVE_ERROR_LEAK}
 * prevention, {@code Artifact#nodeId} causal origin preservation, and M6 RealWorld Conduit compaction.
 */
class PolicyCompactionComplianceM6Test {

    private final RosettaCompiler compiler = new RosettaCompiler();

    private static Path repoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("settings.gradle"))) return cwd;
        Path p = cwd.getParent();
        return (p != null && Files.exists(p.resolve("settings.gradle"))) ? p : cwd;
    }

    private static Path m6Dir() {
        return repoRoot().resolve("examples/realworld-rosetta-m6");
    }

    @Test
    void grammarV02ResourceAndM6RealWorldSequentialPatchesAreCanonicalAndIncludePoliciesInSlice() throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("grammar/rosetta-v0.2.gbnf")) {
            assertNotNull(in, "rosetta-v0.2.gbnf must be packaged in compiler resources");
            String gbnf = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(gbnf.contains("policy-block"));
            assertTrue(gbnf.contains("use-policy-line"));
            assertTrue(gbnf.contains("serve "));
        }

        String v1 = Files.readString(m6Dir().resolve("patches/realworld-v1.ros"), StandardCharsets.UTF_8);
        String p1 = Files.readString(m6Dir().resolve("patches/rw-mnt-1-reading-time.ndjson"), StandardCharsets.UTF_8);
        String p2 = Files.readString(m6Dir().resolve("patches/rw-mnt-2-locked-guard.ndjson"), StandardCharsets.UTF_8);
        String p3 = Files.readString(m6Dir().resolve("patches/rw-mnt-3-markdown-sha256.ndjson"), StandardCharsets.UTF_8);

        assertEquals(21, compiler.check("realworld_m6_v1.ros", v1).checkedArtifacts().size());

        PatchResult after1 = compiler.patchAndCheck(v1, p1);
        PatchResult after2 = compiler.patchAndCheck(after1.canonicalSource(), p2);
        PatchResult after3 = compiler.patchAndCheck(after2.canonicalSource(), p3);

        Path m6RosPath = m6Dir().resolve("src/realworld.ros");
        String m6OnDisk = Files.readString(m6RosPath, StandardCharsets.UTF_8);
        assertEquals(-1, m6OnDisk.indexOf('\r'));
        assertEquals(m6OnDisk, after3.canonicalSource(), "M6 NDJSON patches must reproduce realworld.ros byte-for-byte");
        assertEquals(m6OnDisk, compiler.format(m6OnDisk), "M6 realworld.ros must be in canonical normal form");

        // Verify O(1) vertical slice includes referenced policies & transitive schemas, excluding unrelated ones
        ByteArrayOutputStream sliceOut = new ByteArrayOutputStream();
        ByteArrayOutputStream errOut = new ByteArrayOutputStream();
        assertEquals(0, RosettaCli.run(new String[]{"slice", m6RosPath.toString(), "Article.Export"},
                new PrintStream(sliceOut, true, StandardCharsets.UTF_8),
                new PrintStream(errOut, true, StandardCharsets.UTF_8)), errOut.toString(StandardCharsets.UTF_8));
        String slice = sliceOut.toString(StandardCharsets.UTF_8);
        assertTrue(slice.contains("policy HttpStd"));
        assertTrue(slice.contains("policy ArtStd"));
        assertTrue(slice.contains("schema Slug"));
        assertTrue(slice.contains("artifact Article.Export"));
        assertFalse(slice.contains("policy Unique409"));
        assertFalse(slice.contains("artifact User.Register"));

        // Verify M5 v0.1 DagIndex SHA-256 is 100% preserved without a single bit change!
        String m5Src = Files.readString(repoRoot().resolve("examples/realworld-rosetta-m5/src/realworld.ros"), StandardCharsets.UTF_8);
        CompiledJvmUnit m5Unit = compiler.compileToJvm("realworld_m5.ros", m5Src);
        String m5DagSha = dev.rosetta.runtime.port.mem.JvmSha256Port.INSTANCE.sha256Hex(
                m5Unit.dagIndex().toJson().getBytes(StandardCharsets.UTF_8));
        assertEquals("7361cd07b54abdce34831111b79cfd111654e2d7dbf5a7fcd55e6a01e407d6e4", m5DagSha);
    }

    @Test
    void policyCompactionEnforcesNoWildcardsNonVacuityMarangetTotalityAndGdprLeakBlock() {
        // 1. Reject wildcard `_` in policy declaration
        String wildcardPol = """
                module bad_pol_wildcard

                policy CatchAll {
                  | _ -> Http.fail(500, "ERR", "INTERNAL", "Catch all", [])
                }

                artifact Health.Check [Http] -> HttpOut {
                  on http GET "/health"
                  emit Http.reply(200, {status: "UP"})
                }
                """;
        assertThrows(RosettaCompileException.class, () -> compiler.check("wildcard.ros", wildcardPol));

        // 2. Reject missing required error variant when policy only covers DbIo and omits Unique
        String missingUnique = """
                module bad_pol_missing

                @table("items")
                schema Item {
                  @pk id: uuid,
                  @unique("uq_items_code") code: str(1..20)
                }

                policy OnlyDbIo {
                  | DbIo(msg) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                }

                artifact Item.Create [Http, Db, Id] -> HttpOut {
                  on http POST "/items"
                  use policy OnlyDbIo
                  id = Id.uuid()
                  saved = Db.insert[Item]("items", {id: id, code: "A"})
                  emit Http.reply(201, saved)
                }
                """;
        RosettaCompileException exMissing = assertThrows(RosettaCompileException.class,
                () -> compiler.check("missing.ros", missingUnique));
        assertEquals("UNHANDLED_ERROR_VARIANT", exMissing.diagnostics().get(0).code());
        assertTrue(exMissing.diagnostics().get(0).expect().toString().contains("Unique"));

        // 3. Reject vacuous `use policy` or inapplicable node `@Policy`
        String vacuousUse = """
                module bad_vacuous

                policy UnusedErr {
                  | FsIo(errno, msg) -> Http.fail(503, "FS", "FS_IO", "fs", [])
                }

                artifact Health.Check [Http] -> HttpOut {
                  on http GET "/health"
                  use policy UnusedErr
                  emit Http.reply(200, {status: "UP"})
                }
                """;
        assertThrows(RosettaCompileException.class, () -> compiler.check("vacuous.ros", vacuousUse));

        // 4. Reject GDPR @pii / @secret leak into Http.fail inside policy or explicit error arm!
        String gdprLeakInPolicy = """
                module bad_gdpr_pol

                @table("users")
                schema User {
                  @pk id: uuid,
                  @pii email: str(3..120),
                  @secret passwordHash: str(1..255)
                }

                policy LeakEmail(@pii leaked: str) {
                  | NotFound -> Http.fail(404, "NOT_FOUND", "NOT_FOUND", leaked, [])
                }

                artifact Health.Check [Http] -> HttpOut {
                  on http GET "/health"
                  emit Http.reply(200, {status: "UP"})
                }
                """;
        RosettaCompileException exLeak1 = assertThrows(RosettaCompileException.class,
                () -> compiler.check("leak1.ros", gdprLeakInPolicy));
        assertEquals("SENSITIVE_ERROR_LEAK", exLeak1.diagnostics().get(0).code());

        String gdprLeakViaCallSite = """
                module bad_gdpr_call

                @table("users")
                schema User {
                  @pk id: uuid,
                  @pii email: str(3..120)
                }

                schema Req {
                  @pii email: str(3..120)
                }

                policy Custom404(detail: str) {
                  | NotFound -> Http.fail(404, "NF", "NOT_FOUND", detail, [])
                }

                artifact User.Find [Http, Db] -> HttpOut {
                  on http POST "/find"
                  body = Http.bind[Req]("body")
                    | BadRequest(m) -> Http.fail(400, "BAD", "CONTRACT", m, [])
                    | Invalid(e) -> Http.fail(422, "VAL", "VALIDATION", "bad", e)
                  u = Db.getBy[User]("users", "email", body.email)
                    | @Custom404(body.email)
                    | DbIo(m) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                  emit Http.reply(200, u)
                }
                """;
        // Note: explicit arm after @Policy is rejected at parse, let's put DbIo before @Custom404 to test call-site GDPR leak!
        String gdprLeakCallSiteOrdered = gdprLeakViaCallSite.replace(
                "    | @Custom404(body.email)\n    | DbIo(m) -> Http.fail(500, \"ERR\", \"INTERNAL\", \"db\", [])",
                "    | DbIo(m) -> Http.fail(500, \"ERR\", \"INTERNAL\", \"db\", [])\n    | @Custom404(body.email)");
        RosettaCompileException exLeak2 = assertThrows(RosettaCompileException.class,
                () -> compiler.check("leak2.ros", gdprLeakCallSiteOrdered));
        assertEquals("SENSITIVE_ERROR_LEAK", exLeak2.diagnostics().get(0).code());
    }

    @Test
    @SuppressWarnings("unchecked")
    void m6RealWorldRunsPureUnderOneSecondAndPreservesExactOriginNodeAndGdprScrubbing(@TempDir Path tempDir) throws Exception {
        String m6Src = Files.readString(m6Dir().resolve("src/realworld.ros"), StandardCharsets.UTF_8);
        CompiledJvmUnit unit = compiler.compileToJvm("realworld_m6.ros", m6Src);
        CapabilityBytecodeVerifier.verifyArtifactClasses(unit.artifactClassBytes());
        assertEquals(21, unit.artifactClassBinaryNames().size());

        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> arts = (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        long t0 = System.nanoTime();
        EvidenceVector purePorts = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        FixedClockPort clock = (FixedClockPort) purePorts.clock();
        MemFsPort memFs = (MemFsPort) purePorts.fs();

        HttpOut reg = invoke(arts, purePorts, "User.Register", HttpIngress.of("POST", "/api/users", Map.of(), Map.of(),
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice\",\"password\":\"S3cur3Pass!\"}"));
        assertEquals(201, reg.status());
        String tok = String.valueOf(Values.asMap(reg.body()).get("token"));

        clock.advance(Duration.ofSeconds(1));
        HttpOut artOut = invoke(arts, purePorts, "Article.Create",
                new HttpIngress("POST", "/api/articles", Map.of(), Map.of(),
                        "{\"title\":\"Policy Compaction\",\"description\":\"M6\",\"body\":\"" + "word ".repeat(401).trim() + "\",\"tagList\":[\"m6\",\"smt\"]}",
                        Map.of("Authorization", "Token " + tok)));
        assertEquals(201, artOut.status());
        assertEquals(3, Values.asInt(Values.asMap(artOut.body()).get("readingTimeMinutes")));

        HttpOut listOut = invoke(arts, purePorts, "Article.List",
                HttpIngress.of("GET", "/api/articles", Map.of(), Map.of("tag", "smt"), ""));
        assertEquals(1, ((PageResult<?>) listOut.body()).totalItems());

        HttpOut expOut = invoke(arts, purePorts, "Article.Export",
                HttpIngress.of("POST", "/api/articles/policy-compaction/export", Map.of("slug", "policy-compaction"), Map.of(), "{\"format\":\"MARKDOWN\"}"));
        assertEquals(200, expOut.status());
        assertTrue(memFs.readFile("article-policy-compaction.md").isPresent());
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(elapsedMs < 1000.0);

        // Verify NodePatchEngine use_policy, replace_node & wire_error policy op
        PatchResult wirePol = compiler.patchAndCheck("""
                module wire_pol_test
                @table("users")
                schema U { @pk id: uuid }
                policy Bnd {
                  | BadRequest(m) -> Http.fail(400, "B", "CONTRACT", m, [])
                  | Invalid(e) -> Http.fail(422, "V", "VALIDATION", "v", e)
                }
                policy P404 {
                  | NotFound -> Http.fail(404, "NF", "NOT_FOUND", "nf", [])
                  | DbIo(m) -> Http.fail(500, "ERR", "INTERNAL", "db", [])
                }
                artifact U.Get [Http, Db] -> HttpOut {
                  on http GET "/u/{id}"
                  id = Http.bind[uuid]("path.id")
                    | BadRequest(m) -> Http.fail(400, "B", "CONTRACT", m, [])
                    | Invalid(e) -> Http.fail(422, "V", "VALIDATION", "v", e)
                  u = Db.get[U]("users", id)
                    | NotFound -> Http.fail(404, "OLD", "NOT_FOUND", "old", [])
                    | DbIo(m) -> Http.fail(500, "E", "INTERNAL", "e", [])
                  emit Http.reply(200, u)
                }
                """, """
                {"op":"use_policy","artifact":"U.Get","policies":["Bnd"]}
                {"op":"replace_node","artifact":"U.Get","node":"id","expr":"Http.bind[uuid](\\"path.id\\")","arms":[]}
                {"op":"replace_node","artifact":"U.Get","node":"u","expr":"Db.get[U](\\"users\\", id)","arms":[]}
                {"op":"wire_error","artifact":"U.Get","node":"u","policy":"P404"}
                """);
        assertTrue(wirePol.canonicalSource().contains("use policy Bnd"));
        assertTrue(wirePol.canonicalSource().contains("| @P404"));

        // Verify live H2 fault injection preserves `User.Register#saved` origin (NOT collapsed to HttpStd!) + GDPR scrubbing
        String h2Url = "jdbc:h2:mem:rw_m6_pol_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        List<String> diags = new CopyOnWriteArrayList<>();
        List<ReplayCapsule> capsules = new CopyOnWriteArrayList<>();
        try (JdbcDbPort jdbc = JdbcDbPort.create(h2Url, "sa", "", unit.ddlSql())) {
            try (Connection c = jdbc.dataSource().getConnection(); Statement st = c.createStatement()) {
                st.execute("ALTER TABLE users ADD CONSTRAINT ck_m6_email CHECK (email <> 'blocked-pii@hospital.it')");
            }
            ClockPort sysClock = ClockPort.system();
            EvidenceVector prod = EvidenceVector.builder()
                    .http(new StandardHttpPort(sysClock))
                    .db(jdbc)
                    .fs(new NioFsPort(tempDir.resolve("exp")))
                    .clock(sysClock)
                    .id(IdPort.random())
                    .hash(HashPort.sha256())
                    .auth(new JwtAuthPort(sysClock))
                    .build();
            try (LoomHttpServer srv = LoomHttpServer.builder(prod)
                    .port(0)
                    .dagIndex(unit.dagIndex())
                    .diagnosticSink(diags::add)
                    .capsuleSink(capsules::add)
                    .route("POST", "/api/users", "User.Register",
                            unit.dagIndex().artifact("User.Register").artifactHash(), arts.get("User.Register"))
                    .build().start()) {
                HttpResponse<String> resp = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + srv.boundPort() + "/api/users"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"email\":\"blocked-pii@hospital.it\",\"username\":\"rossi\",\"password\":\"UltraSecret99!\"}"))
                                .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(500, resp.statusCode());
                assertFalse(resp.body().contains("UltraSecret99!"));
                assertEquals(1, diags.size());
                UnifiedDiagnosticEnvelope env = UnifiedDiagnosticEnvelope.fromJson(diags.get(0));
                assertEquals("User.Register#saved", env.origin(), "Policy expansion must preserve exact Artifact#nodeId origin");
                assertFalse(diags.get(0).contains("UltraSecret99!"));
                assertFalse(diags.get(0).contains("blocked-pii@hospital.it"));

                ReplayResult rr = ReplayRunner.replay(arts.get("User.Register"), capsules.get(0), unit.dagIndex());
                assertNotNull(rr.diagnostic());
                assertEquals("User.Register#saved", rr.diagnostic().origin());
                assertTrue(rr.durationMillis() < 5.0);
            }
        }
    }

    private static HttpOut invoke(Map<String, ArtifactInvoker> arts, EvidenceVector ports, String name, HttpIngress in) {
        EvidenceVector reqPorts = ports.withHttp(ports.http().withRequestContext(in.rawPath(), ports.clock()));
        return (HttpOut) arts.get(name).invoke(reqPorts, new ExecutionTraceBuffer(), in);
    }
}
