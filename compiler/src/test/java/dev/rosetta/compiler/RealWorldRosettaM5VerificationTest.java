package dev.rosetta.compiler;

import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import dev.rosetta.compiler.cli.RosettaCli;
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
import dev.rosetta.runtime.port.http.ApiErrorResponse;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.LoomHttpServer;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.JvmSha256Port;
import dev.rosetta.runtime.port.mem.MemFsPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Milestone M5 Level-2 ({@code RealWorld Conduit + File Export}, 21 endpoints) verification suite:
 * atomic NDJSON patches ({@code RW-MNT-1..3}), full 21-endpoint {@code TestPure} execution {@code < 1s},
 * {@code CapabilityBytecodeVerifier} + {@code java -Xverify:all}, live H2/NIO/Loom fault-injection &
 * {@code ReplayCapsule < 5 ms}, GDPR scrubbing on {@code @secret}/{@code @pii}/{@code @pseudo},
 * Tier-0 route index & {@code O(1)} vertical slice extraction, and cross-target WASM/WIT parity.
 */
class RealWorldRosettaM5VerificationTest {

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private final RosettaCompiler compiler = new RosettaCompiler();

    private static Path repoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("settings.gradle"))) return cwd;
        Path p = cwd.getParent();
        return (p != null && Files.exists(p.resolve("settings.gradle"))) ? p : cwd;
    }

    private static Path v1Ros() {
        return repoRoot().resolve("examples/realworld-rosetta/src/realworld.ros");
    }

    private static Path v2Dir() {
        return repoRoot().resolve("examples/realworld-rosetta-m5");
    }

    private static Path v2Ros() {
        return v2Dir().resolve("src/realworld.ros");
    }

    private static String jdkTool(String name) {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve(name + ".exe");
        return Files.exists(exe) ? exe.toString() : bin.resolve(name).toString();
    }

    @Test
    void sequentialNdjsonPatchesReproduceRealWorldV2AndExtractSubLinearIndexAndSlice() throws IOException {
        String v1 = Files.readString(v1Ros(), StandardCharsets.UTF_8);
        String p1 = Files.readString(v2Dir().resolve("patches/rw-mnt-1-reading-time.ndjson"), StandardCharsets.UTF_8);
        String p2 = Files.readString(v2Dir().resolve("patches/rw-mnt-2-locked-guard.ndjson"), StandardCharsets.UTF_8);
        String p3 = Files.readString(v2Dir().resolve("patches/rw-mnt-3-markdown-sha256.ndjson"), StandardCharsets.UTF_8);

        assertEquals(21, compiler.check("realworld_v1.ros", v1).checkedArtifacts().size());

        PatchResult after1 = compiler.patchAndCheck(v1, p1);
        assertEquals(5, after1.appliedOps());
        PatchResult after2 = compiler.patchAndCheck(after1.canonicalSource(), p2);
        assertEquals(6, after2.appliedOps());
        PatchResult after3 = compiler.patchAndCheck(after2.canonicalSource(), p3);
        assertEquals(7, after3.appliedOps());

        String v2OnDisk = Files.readString(v2Ros(), StandardCharsets.UTF_8);
        assertEquals(-1, v2OnDisk.indexOf('\r'), "v2 realworld.ros must use LF line endings");
        assertEquals(v2OnDisk, after3.canonicalSource(), "RW-MNT-1..3 NDJSON patches must match v2 byte-for-byte");
        assertEquals(v2OnDisk, compiler.format(v2OnDisk), "v2 realworld.ros must be canonical");

        // Tier-0 route index & O(1) vertical slice via RosettaCli
        ByteArrayOutputStream idxOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        assertEquals(0, RosettaCli.run(new String[]{"index", v2Ros().toString()},
                new PrintStream(idxOut, true, StandardCharsets.UTF_8),
                new PrintStream(cliErr, true, StandardCharsets.UTF_8)), cliErr.toString(StandardCharsets.UTF_8));
        String indexText = idxOut.toString(StandardCharsets.UTF_8);
        assertEquals(22, indexText.split("\n").length); // 1 header + 21 artifacts
        assertTrue(indexText.contains("POST /api/articles/{slug}/export -> Article.Export"));

        ByteArrayOutputStream sliceOut = new ByteArrayOutputStream();
        assertEquals(0, RosettaCli.run(new String[]{"slice", v2Ros().toString(), "Article.Export"},
                new PrintStream(sliceOut, true, StandardCharsets.UTF_8),
                new PrintStream(cliErr, true, StandardCharsets.UTF_8)), cliErr.toString(StandardCharsets.UTF_8));
        String exportSlice = sliceOut.toString(StandardCharsets.UTF_8);
        assertTrue(exportSlice.contains("artifact Article.Export"));
        assertTrue(exportSlice.contains("schema Article"));
        assertTrue(exportSlice.contains("schema ExportArticleReq"));
        assertTrue(exportSlice.contains("schema ExportFormat"));
        assertFalse(exportSlice.contains("artifact User.Register"));
        assertFalse(exportSlice.contains("artifact Comment.Delete"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pureEffectSuiteCoversAll21RealWorldEndpointsUnderOneSecond() throws Exception {
        String v2 = Files.readString(v2Ros(), StandardCharsets.UTF_8);
        CompiledJvmUnit unit = compiler.compileToJvm("realworld_v2.ros", v2);
        assertEquals(21, unit.artifactClassBinaryNames().size());

        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> arts = (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        long coldStart = System.nanoTime();
        runAll21EndpointsPure(mainCls, arts);
        double coldMs = (System.nanoTime() - coldStart) / 1_000_000.0;

        runAll21EndpointsPure(mainCls, arts);
        runAll21EndpointsPure(mainCls, arts);

        long warmStart = System.nanoTime();
        runAll21EndpointsPure(mainCls, arts);
        double warmMs = (System.nanoTime() - warmStart) / 1_000_000.0;

        System.out.printf(Locale.ROOT, "[M5-PURE] cold_ms=%.3f warm_ms=%.3f artifacts=%d%n", coldMs, warmMs, arts.size());
        assertTrue(coldMs < 1000.0, "Cold 21-endpoint TestPure exceeded 1s: " + coldMs);
        assertTrue(warmMs < 1000.0, "Warm 21-endpoint TestPure exceeded 1s: " + warmMs);
    }

    @SuppressWarnings("unchecked")
    private static void runAll21EndpointsPure(Class<?> mainCls, Map<String, ArtifactInvoker> arts) throws Exception {
        EvidenceVector ports = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        FixedClockPort clock = (FixedClockPort) ports.clock();
        MemFsPort memFs = (MemFsPort) ports.fs();

        // 1. GET /health
        HttpOut health = invoke(arts, ports, "Health.Check", HttpIngress.of("GET", "/health", Map.of(), Map.of(), ""));
        assertEquals(200, health.status());

        // 2. POST /api/users (alice + bob) + duplicate 409
        HttpOut regAlice = invoke(arts, ports, "User.Register", HttpIngress.of("POST", "/api/users", Map.of(), Map.of(),
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice\",\"password\":\"S3cur3Pass!\"}"));
        assertEquals(201, regAlice.status());
        String aliceTok = String.valueOf(Values.asMap(regAlice.body()).get("token"));
        assertFalse(Values.asMap(regAlice.body()).containsKey("passwordHash"));

        clock.advance(Duration.ofSeconds(1));
        HttpOut regBob = invoke(arts, ports, "User.Register", HttpIngress.of("POST", "/api/users", Map.of(), Map.of(),
                "{\"email\":\"bob@conduit.dev\",\"username\":\"bob\",\"password\":\"BobPass123!\"}"));
        assertEquals(201, regBob.status());
        String bobTok = String.valueOf(Values.asMap(regBob.body()).get("token"));

        HttpOut dupUser = invoke(arts, ports, "User.Register", HttpIngress.of("POST", "/api/users", Map.of(), Map.of(),
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice2\",\"password\":\"S3cur3Pass!\"}"));
        assertEquals(409, dupUser.status());
        assertEquals("DUPLICATE_USER", ((ApiErrorResponse) dupUser.body()).code());

        // 3. POST /api/users/login (ok + 401 bad password)
        HttpOut loginOk = invoke(arts, ports, "User.Login", HttpIngress.of("POST", "/api/users/login", Map.of(), Map.of(),
                "{\"email\":\"alice@conduit.dev\",\"password\":\"S3cur3Pass!\"}"));
        assertEquals(200, loginOk.status());
        HttpOut loginBad = invoke(arts, ports, "User.Login", HttpIngress.of("POST", "/api/users/login", Map.of(), Map.of(),
                "{\"email\":\"alice@conduit.dev\",\"password\":\"WrongPass!\"}"));
        assertEquals(401, loginBad.status());
        assertEquals("INVALID_CREDENTIALS", ((ApiErrorResponse) loginBad.body()).code());

        // 4. GET /api/user (401 without token + 200 with Token header)
        assertEquals(401, invoke(arts, ports, "User.Current",
                HttpIngress.of("GET", "/api/user", Map.of(), Map.of(), "")).status());
        HttpOut curAlice = invoke(arts, ports, "User.Current",
                new HttpIngress("GET", "/api/user", Map.of(), Map.of(), "", Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, curAlice.status());
        assertEquals("alice", Values.asMap(curAlice.body()).get("username"));

        // 5. PUT /api/user
        HttpOut updAlice = invoke(arts, ports, "User.Update",
                new HttpIngress("PUT", "/api/user", Map.of(), Map.of(), "{\"bio\":\"Lead AI Architect\"}",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, updAlice.status());
        assertEquals("Lead AI Architect", Values.asMap(updAlice.body()).get("bio"));

        // 6-8. Profiles: Get, Follow (422 self-follow + 200), Unfollow
        HttpOut profBobAnon = invoke(arts, ports, "Profile.Get",
                HttpIngress.of("GET", "/api/profiles/bob", Map.of("username", "bob"), Map.of(), ""));
        assertEquals(200, profBobAnon.status());
        assertEquals(false, Values.asMap(profBobAnon.body()).get("following"));

        HttpOut selfFollow = invoke(arts, ports, "Profile.Follow",
                new HttpIngress("POST", "/api/profiles/alice/follow", Map.of("username", "alice"), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(422, selfFollow.status());
        assertEquals("SELF_FOLLOW_FORBIDDEN", ((ApiErrorResponse) selfFollow.body()).code());

        HttpOut followBob = invoke(arts, ports, "Profile.Follow",
                new HttpIngress("POST", "/api/profiles/bob/follow", Map.of("username", "bob"), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, followBob.status());
        assertEquals(true, Values.asMap(followBob.body()).get("following"));

        HttpOut profBobAuth = invoke(arts, ports, "Profile.Get",
                new HttpIngress("GET", "/api/profiles/bob", Map.of("username", "bob"), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(true, Values.asMap(profBobAuth.body()).get("following"));

        // 9. POST /api/articles (250-word body -> readingTimeMinutes = 2!)
        String body250Words = "rosetta ".repeat(250).trim();
        clock.advance(Duration.ofSeconds(1));
        HttpOut createArt = invoke(arts, ports, "Article.Create",
                new HttpIngress("POST", "/api/articles", Map.of(), Map.of(),
                        "{\"title\":\"Rosetta Level Two\",\"description\":\"Sub-linear scaling\",\"body\":\"" + body250Words + "\",\"tagList\":[\"wasm\",\"ai\"]}",
                        Map.of("Authorization", "Token " + bobTok)));
        assertEquals(201, createArt.status());
        Map<String, Object> art = Values.asMap(createArt.body());
        assertEquals("rosetta-level-two", art.get("slug"));
        assertEquals(2, Values.asInt(art.get("readingTimeMinutes")));
        assertEquals(false, art.get("locked"));

        // 15-16. Favorite & Unfavorite
        HttpOut fav = invoke(arts, ports, "Article.Favorite",
                new HttpIngress("POST", "/api/articles/rosetta-level-two/favorite", Map.of("slug", "rosetta-level-two"), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, fav.status());
        assertEquals(1, Values.asInt(Values.asMap(fav.body()).get("favoritesCount")));

        // 10. GET /api/articles (filter by tag, author, favorited)
        HttpOut listByTag = invoke(arts, ports, "Article.List",
                HttpIngress.of("GET", "/api/articles", Map.of(), Map.of("tag", "wasm", "author", "bob", "favorited", "alice"), ""));
        assertEquals(200, listByTag.status());
        PageResult<Map<String, Object>> page = (PageResult<Map<String, Object>>) listByTag.body();
        assertEquals(1, page.totalItems());
        assertEquals(2, Values.asInt(page.items().get(0).get("readingTimeMinutes")));

        // 11. GET /api/articles/feed (alice follows bob -> sees bob's article)
        HttpOut feed = invoke(arts, ports, "Article.Feed",
                new HttpIngress("GET", "/api/articles/feed", Map.of(), Map.of("page", "0", "size", "10"), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, feed.status());
        assertEquals(1, ((PageResult<?>) feed.body()).totalItems());

        // 12. GET /api/articles/{slug}
        HttpOut getArt = invoke(arts, ports, "Article.Get",
                HttpIngress.of("GET", "/api/articles/rosetta-level-two", Map.of("slug", "rosetta-level-two"), Map.of(), ""));
        assertEquals(200, getArt.status());

        // 17-19. Comments: Create, List, Delete (403 non-owner + 204 owner)
        HttpOut cmtCreate = invoke(arts, ports, "Comment.Create",
                new HttpIngress("POST", "/api/articles/rosetta-level-two/comments", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"body\":\"Great sub-linear proof!\"}", Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(201, cmtCreate.status());
        UUID cmtId = Values.asUuid(Values.asMap(cmtCreate.body()).get("id"));

        HttpOut cmtList = invoke(arts, ports, "Comment.List",
                HttpIngress.of("GET", "/api/articles/rosetta-level-two/comments", Map.of("slug", "rosetta-level-two"), Map.of(), ""));
        assertEquals(200, cmtList.status());
        assertEquals(1, Values.asList(Values.asMap(cmtList.body()).get("comments")).size());

        HttpOut cmtDelForbidden = invoke(arts, ports, "Comment.Delete",
                new HttpIngress("DELETE", "/api/articles/rosetta-level-two/comments/" + cmtId,
                        Map.of("slug", "rosetta-level-two", "id", cmtId.toString()), Map.of(), "",
                        Map.of("Authorization", "Token " + bobTok)));
        assertEquals(403, cmtDelForbidden.status());

        HttpOut cmtDelOk = invoke(arts, ports, "Comment.Delete",
                new HttpIngress("DELETE", "/api/articles/rosetta-level-two/comments/" + cmtId,
                        Map.of("slug", "rosetta-level-two", "id", cmtId.toString()), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(204, cmtDelOk.status());

        // 20. GET /api/tags
        HttpOut tagsOut = invoke(arts, ports, "Tag.List", HttpIngress.of("GET", "/api/tags", Map.of(), Map.of(), ""));
        assertEquals(200, tagsOut.status());
        assertEquals(List.of("ai", "wasm"), Values.asMap(tagsOut.body()).get("tags"));

        // 13. PUT /api/articles/{slug}: 403 non-author, 409 stale version, 200 lock=true, then 409 ARTICLE_LOCKED on PUT & Comment.Create
        HttpOut updForbidden = invoke(arts, ports, "Article.Update",
                new HttpIngress("PUT", "/api/articles/rosetta-level-two", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"title\":\"Hijack\",\"description\":\"d\",\"body\":\"b\",\"tagList\":[\"ai\"],\"expectedVersion\":1}",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(403, updForbidden.status());

        HttpOut updStale = invoke(arts, ports, "Article.Update",
                new HttpIngress("PUT", "/api/articles/rosetta-level-two", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"title\":\"Rosetta Level Two\",\"description\":\"d\",\"body\":\"b\",\"tagList\":[\"ai\"],\"expectedVersion\":9}",
                        Map.of("Authorization", "Token " + bobTok)));
        assertEquals(409, updStale.status());
        assertEquals("OPTIMISTIC_LOCK_CONFLICT", ((ApiErrorResponse) updStale.body()).code());

        HttpOut lockArt = invoke(arts, ports, "Article.Update",
                new HttpIngress("PUT", "/api/articles/rosetta-level-two", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"title\":\"Rosetta Level Two\",\"description\":\"Sub-linear scaling\",\"body\":\"short body\",\"tagList\":[\"wasm\",\"ai\"],\"expectedVersion\":1,\"locked\":true}",
                        Map.of("Authorization", "Token " + bobTok)));
        assertEquals(200, lockArt.status());
        assertEquals(true, Values.asMap(lockArt.body()).get("locked"));
        assertEquals(1, Values.asInt(Values.asMap(lockArt.body()).get("readingTimeMinutes")));

        HttpOut updLocked = invoke(arts, ports, "Article.Update",
                new HttpIngress("PUT", "/api/articles/rosetta-level-two", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"title\":\"Blocked\",\"description\":\"d\",\"body\":\"b\",\"tagList\":[\"ai\"],\"expectedVersion\":2,\"locked\":false}",
                        Map.of("Authorization", "Token " + bobTok)));
        assertEquals(409, updLocked.status());
        assertEquals("ARTICLE_LOCKED", ((ApiErrorResponse) updLocked.body()).code());

        HttpOut cmtLocked = invoke(arts, ports, "Comment.Create",
                new HttpIngress("POST", "/api/articles/rosetta-level-two/comments", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"body\":\"blocked comment\"}", Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(409, cmtLocked.status());
        assertEquals("ARTICLE_LOCKED", ((ApiErrorResponse) cmtLocked.body()).code());

        // 21. POST /api/articles/{slug}/export (JSON & MARKDOWN + SHA-256)
        HttpOut expJson = invoke(arts, ports, "Article.Export",
                HttpIngress.of("POST", "/api/articles/rosetta-level-two/export", Map.of("slug", "rosetta-level-two"), Map.of(), "{}"));
        assertEquals(200, expJson.status());
        Map<String, Object> expJsonMap = Values.asMap(expJson.body());
        byte[] jsonBytes = memFs.readFile("article-rosetta-level-two.json").orElseThrow();
        assertEquals(JvmSha256Port.INSTANCE.sha256Hex(jsonBytes), expJsonMap.get("checksumSha256"));
        assertTrue(SHA256_HEX.matcher(String.valueOf(expJsonMap.get("checksumSha256"))).matches());

        HttpOut expMd = invoke(arts, ports, "Article.Export",
                HttpIngress.of("POST", "/api/articles/rosetta-level-two/export", Map.of("slug", "rosetta-level-two"), Map.of(),
                        "{\"format\":\"MARKDOWN\"}"));
        assertEquals(200, expMd.status());
        Map<String, Object> expMdMap = Values.asMap(expMd.body());
        assertEquals("MARKDOWN", expMdMap.get("format"));
        assertEquals("article-rosetta-level-two.md", expMdMap.get("fileName"));
        byte[] mdBytes = memFs.readFile("article-rosetta-level-two.md").orElseThrow();
        assertEquals(JvmSha256Port.INSTANCE.sha256Hex(mdBytes), expMdMap.get("checksumSha256"));
        String mdText = new String(mdBytes, StandardCharsets.UTF_8);
        assertTrue(mdText.contains("tags: [ai, wasm]"));
        assertTrue(mdText.contains("locked: true"));
        assertTrue(mdText.contains("# Rosetta Level Two"));

        // 16. Unfavorite + 8. Unfollow + 14. Delete article cascade
        HttpOut unfav = invoke(arts, ports, "Article.Unfavorite",
                new HttpIngress("DELETE", "/api/articles/rosetta-level-two/favorite", Map.of("slug", "rosetta-level-two"), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, unfav.status());
        assertEquals(0, Values.asInt(Values.asMap(unfav.body()).get("favoritesCount")));

        HttpOut unfollow = invoke(arts, ports, "Profile.Unfollow",
                new HttpIngress("DELETE", "/api/profiles/bob/follow", Map.of("username", "bob"), Map.of(), "",
                        Map.of("Authorization", "Token " + aliceTok)));
        assertEquals(200, unfollow.status());
        assertEquals(false, Values.asMap(unfollow.body()).get("following"));

        HttpOut delArt = invoke(arts, ports, "Article.Delete",
                new HttpIngress("DELETE", "/api/articles/rosetta-level-two", Map.of("slug", "rosetta-level-two"), Map.of(), "",
                        Map.of("Authorization", "Token " + bobTok)));
        assertEquals(204, delArt.status());
        assertNull(delArt.body());
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildRealWorldJarsWasmTargetVerifyBytecodeAndLiveFaultCapsulesWithGdprScrubbing(@TempDir Path tempDir) throws Exception {
        String v1Src = Files.readString(v1Ros(), StandardCharsets.UTF_8);
        String v2Src = Files.readString(v2Ros(), StandardCharsets.UTF_8);

        Path benchOut = repoRoot().resolve("bench-out");
        Files.createDirectories(benchOut);
        Path v1Jar = benchOut.resolve("realworld-rosetta.jar");
        Path v2Jar = benchOut.resolve("realworld-rosetta-m5.jar");
        Path wasmOutDir = benchOut.resolve("realworld-rosetta-m5-wasm");

        CompiledJvmUnit v1Unit = compiler.compileToJar("realworld_v1.ros", v1Src, v1Jar);
        CompiledJvmUnit v2Unit = compiler.compileToJar("realworld_v2.ros", v2Src, v2Jar);
        CompiledWasmUnit wasmUnit = compiler.compileToWasmDir("realworld_v2.ros", v2Src, wasmOutDir);

        // Capability confinement + cross-target DagIndex parity
        CapabilityBytecodeVerifier.verifyArtifactClasses(v1Unit.artifactClassBytes());
        CapabilityBytecodeVerifier.verifyArtifactClasses(v2Unit.artifactClassBytes());
        assertEquals(v2Unit.dagIndex().toJson(), wasmUnit.dagIndex().toJson());

        // Verify java -Xverify:all -Djdk.tracePinnedThreads=full --verify on BOTH uber-jars
        String javaTool = jdkTool("java");
        for (Path jar : List.of(v1Jar, v2Jar)) {
            Process p = new ProcessBuilder(javaTool, "-Xverify:all", "-Djdk.tracePinnedThreads=full",
                    "-jar", jar.toString(), "--verify").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), "java -Xverify:all failed on " + jar + ":\n" + out);
            assertTrue(out.contains("ROSETTA_VERIFY_OK:realworld_rosetta"), out);
            assertFalse(out.contains("onPinned"), out);
        }

        // Live H2/NIO/Loom fault injection on v2 (RW-FLT-1 DB CHECK + GDPR redaction + Replay < 5 ms)
        ClassLoader cl = v2Unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(v2Unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> arts = (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        String h2Url = "jdbc:h2:mem:rw_m5_live_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        List<String> diagLines = new CopyOnWriteArrayList<>();
        List<ReplayCapsule> capsules = new CopyOnWriteArrayList<>();

        try (JdbcDbPort jdbc = JdbcDbPort.create(h2Url, "sa", "", v2Unit.ddlSql())) {
            ClockPort clock = ClockPort.system();
            EvidenceVector prodPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort(clock))
                    .db(jdbc)
                    .fs(new NioFsPort(tempDir.resolve("rw-exports")))
                    .clock(clock)
                    .id(IdPort.random())
                    .hash(HashPort.sha256())
                    .auth(new JwtAuthPort(clock))
                    .build();

            LoomHttpServer.Builder sb = LoomHttpServer.builder(prodPorts)
                    .port(0)
                    .dagIndex(v2Unit.dagIndex())
                    .diagnosticSink(diagLines::add)
                    .capsuleSink(capsules::add);
            sb.route("POST", "/api/users", "User.Register",
                    v2Unit.dagIndex().artifact("User.Register").artifactHash(), arts.get("User.Register"));
            sb.route("POST", "/api/articles", "Article.Create",
                    v2Unit.dagIndex().artifact("Article.Create").artifactHash(), arts.get("Article.Create"));
            sb.route("POST", "/api/articles/{slug}/export", "Article.Export",
                    v2Unit.dagIndex().artifact("Article.Export").artifactHash(), arts.get("Article.Export"));

            try (LoomHttpServer srv = sb.build().start()) {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + srv.boundPort();

                // Register user and capture token
                HttpResponse<String> reg = client.send(HttpRequest.newBuilder(URI.create(base + "/api/users"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"email\":\"secret-gdpr@hospital.it\",\"username\":\"dr_rossi\",\"password\":\"TopSecretPass99!\"}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(201, reg.statusCode());
                String token = String.valueOf(StrictJsonCodec.readMap(reg.body()).get("token"));

                // RW-FLT-1: inject unmapped CHECK constraint on users to verify GDPR scrubbing of @secret password & @pii email in envelope+capsule!
                try (Connection c = jdbc.dataSource().getConnection(); Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE users ADD CONSTRAINT ck_rw_flt1_email CHECK (email <> 'flt1-pii@hospital.it')");
                }
                HttpResponse<String> fltUser = client.send(HttpRequest.newBuilder(URI.create(base + "/api/users"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"email\":\"flt1-pii@hospital.it\",\"username\":\"flt1_user\",\"password\":\"NeverLeakThisPass!\"}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(500, fltUser.statusCode());
                assertFalse(fltUser.body().contains("ck_rw_flt1_email"));
                assertFalse(fltUser.body().contains("NeverLeakThisPass!"));

                assertEquals(1, diagLines.size());
                String envLine = diagLines.get(0);
                UnifiedDiagnosticEnvelope env = UnifiedDiagnosticEnvelope.fromJson(envLine);
                assertEquals("PORT", env.stage());
                assertEquals("DB_CONSTRAINT", env.code());
                assertEquals("User.Register#saved", env.origin());
                // GDPR check: neither raw password, nor raw pbkdf2 hash, nor raw email appear in envelope or capsule!
                assertFalse(envLine.contains("NeverLeakThisPass!"));
                assertFalse(envLine.contains("pbkdf2$"));
                assertFalse(envLine.contains("flt1-pii@hospital.it"));

                ReplayCapsule cap = capsules.get(0);
                String capJson = cap.toJson();
                assertFalse(capJson.contains("NeverLeakThisPass!"));
                assertFalse(capJson.contains("flt1-pii@hospital.it"));
                assertFalse(capJson.contains("pbkdf2$"));

                // Warm replay < 5 ms
                ReplayCapsule restored = ReplayCapsule.fromJson(capJson);
                ReplayRunner.replay(arts.get("User.Register"), restored, v2Unit.dagIndex());
                ReplayResult rr = ReplayRunner.replay(arts.get("User.Register"), restored, v2Unit.dagIndex());
                assertNotNull(rr.diagnostic());
                assertEquals("User.Register#saved", rr.diagnostic().origin());
                assertTrue(rr.durationMillis() < 5.0, "Replay exceeded 5 ms: " + rr.durationMillis());

                // Verify live Article.Create + Article.Export MARKDOWN over HTTP with Token auth
                HttpResponse<String> artResp = client.send(HttpRequest.newBuilder(URI.create(base + "/api/articles"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Token " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"title\":\"Live Conduit Test\",\"description\":\"Desc\",\"body\":\"Body text\",\"tagList\":[\"m5\"]}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(201, artResp.statusCode());

                HttpResponse<String> expResp = client.send(HttpRequest.newBuilder(URI.create(base + "/api/articles/live-conduit-test/export"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"format\":\"MARKDOWN\"}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, expResp.statusCode());
                assertTrue(expResp.body().contains("\"checksumSha256\""));
            }
        }
    }

    private static HttpOut invoke(
            Map<String, ArtifactInvoker> arts,
            EvidenceVector ports,
            String name,
            HttpIngress ingress
    ) {
        EvidenceVector reqPorts = ports.withHttp(ports.http().withRequestContext(ingress.rawPath(), ports.clock()));
        return (HttpOut) arts.get(name).invoke(reqPorts, new ExecutionTraceBuffer(), ingress);
    }
}
