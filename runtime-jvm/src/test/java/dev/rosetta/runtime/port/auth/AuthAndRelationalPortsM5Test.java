package dev.rosetta.runtime.port.auth;

import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.ExtPortAdapter;
import dev.rosetta.runtime.port.db.DbFilterPredicate;
import dev.rosetta.runtime.port.db.DbPort;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.http.ApiErrorResponse;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.LoomHttpServer;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.MemDbPort;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthAndRelationalPortsM5Test {

    private static final String REALWORLD_DDL = """
            CREATE TABLE users (
              id VARCHAR(36) PRIMARY KEY,
              email VARCHAR(120) NOT NULL UNIQUE,
              username VARCHAR(40) NOT NULL UNIQUE,
              password_hash VARCHAR(255) NOT NULL,
              bio VARCHAR(300) NOT NULL DEFAULT '',
              image VARCHAR(255),
              created_at TIMESTAMP WITH TIME ZONE NOT NULL,
              updated_at TIMESTAMP WITH TIME ZONE NOT NULL
            );
            CREATE TABLE follows (
              id VARCHAR(36) PRIMARY KEY,
              follower_id VARCHAR(36) NOT NULL,
              followed_id VARCHAR(36) NOT NULL,
              created_at TIMESTAMP WITH TIME ZONE NOT NULL,
              CONSTRAINT uq_follows_pair UNIQUE (follower_id, followed_id)
            );
            CREATE TABLE articles (
              id VARCHAR(36) PRIMARY KEY,
              slug VARCHAR(140) NOT NULL UNIQUE,
              title VARCHAR(160) NOT NULL,
              description VARCHAR(300) NOT NULL,
              body VARCHAR(10000) NOT NULL,
              tag_list VARCHAR(1024) NOT NULL DEFAULT '[]',
              author_id VARCHAR(36) NOT NULL,
              author_username VARCHAR(40) NOT NULL,
              favorites_count INTEGER NOT NULL DEFAULT 0,
              version INTEGER NOT NULL DEFAULT 1,
              created_at TIMESTAMP WITH TIME ZONE NOT NULL,
              updated_at TIMESTAMP WITH TIME ZONE NOT NULL
            );
            CREATE TABLE favorites (
              id VARCHAR(36) PRIMARY KEY,
              user_id VARCHAR(36) NOT NULL,
              article_id VARCHAR(36) NOT NULL,
              created_at TIMESTAMP WITH TIME ZONE NOT NULL,
              CONSTRAINT uq_favorites_pair UNIQUE (user_id, article_id)
            );
            """;

    @Test
    void jwtAndPureAuthPortsRoundTripPasswordsAndJwtExpiry() {
        FixedClockPort clock = FixedClockPort.utc2026();
        UUID uid = UUID.fromString("11111111-2222-4333-8444-555555555555");

        JwtAuthPort prodAuth = new JwtAuthPort(clock, "super-secret-256-bit-key-for-rosetta-m5".getBytes(StandardCharsets.UTF_8), 60);
        String pbkdf2 = prodAuth.hashPassword("S3cur3P@ss!");
        assertTrue(pbkdf2.startsWith("pbkdf2$"));
        assertTrue(prodAuth.verifyPassword("S3cur3P@ss!", pbkdf2));
        assertFalse(prodAuth.verifyPassword("wrong", pbkdf2));
        assertFalse(prodAuth.verifyPassword("S3cur3P@ss!", "invalid-format"));

        String jwt = prodAuth.issueToken(uid);
        Outcome<UUID> verified = prodAuth.verifyToken(jwt);
        assertTrue(verified.isOk());
        assertEquals(uid, verified.unwrap());
        assertTrue(prodAuth.verifyToken(jwt + "tampered").isErr());
        assertTrue(prodAuth.verifyToken("").isErr());

        // Expiration enforced via ClockPort
        clock.advance(Duration.ofSeconds(65));
        assertTrue(prodAuth.verifyToken(jwt).isErr());

        // PureAuthPort determinism
        FixedClockPort pureClock = FixedClockPort.utc2026();
        PureAuthPort pureAuth = new PureAuthPort(pureClock);
        String pHash1 = pureAuth.hashPassword("secret123");
        String pHash2 = pureAuth.hashPassword("secret123");
        assertEquals(pHash1, pHash2);
        assertTrue(pureAuth.verifyPassword("secret123", pHash1));
        assertFalse(pureAuth.verifyPassword("other", pHash1));
        String pureJwt = pureAuth.issueToken(uid);
        assertEquals(uid, pureAuth.verifyToken(pureJwt).unwrap());
    }

    @Test
    void jdbcAndMemDbPortsMatchOnRelationalOpsAndPredicates() {
        String h2Url = "jdbc:h2:mem:m5_rel_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        try (JdbcDbPort jdbc = JdbcDbPort.create(h2Url, "sa", "", REALWORLD_DDL)) {
            verifyRelationalContract(jdbc);
        }
        MemDbPort mem = new MemDbPort();
        mem.addUniqueConstraint("users", "email", "uq_users_email");
        mem.addUniqueConstraint("users", "username", "uq_users_username");
        mem.addUniqueConstraint("articles", "slug", "uq_articles_slug");
        verifyRelationalContract(mem);
    }

    private static void verifyRelationalContract(DbPort db) {
        UUID u1 = UUID.fromString("00000000-0000-4000-8000-000000000001");
        UUID u2 = UUID.fromString("00000000-0000-4000-8000-000000000002");
        UUID a1 = UUID.fromString("00000000-0000-4000-8000-000000000011");
        UUID a2 = UUID.fromString("00000000-0000-4000-8000-000000000012");
        Instant t1 = Instant.parse("2026-11-27T08:00:00Z");
        Instant t2 = Instant.parse("2026-11-27T08:01:00Z");

        assertTrue(db.insert(null, "users", mapOf(
                "id", u1, "email", "alice@example.com", "username", "alice",
                "password_hash", "h1", "bio", "", "image", Opt.none(),
                "created_at", t1, "updated_at", t1)).isOk());
        assertTrue(db.insert(null, "users", mapOf(
                "id", u2, "email", "bob@example.com", "username", "bob",
                "password_hash", "h2", "bio", "dev", "image", Opt.some("https://img/b.png"),
                "created_at", t2, "updated_at", t2)).isOk());

        // getBy + updateBy
        assertEquals("alice", db.getBy(null, "users", "email", "alice@example.com").unwrap().get("username"));
        assertTrue(db.getBy(null, "users", "email", "nobody@example.com").isErr());
        assertEquals("updated bio", db.updateBy(null, "users", u1, Map.of("bio", "updated bio")).unwrap().get("bio"));

        // link / exists / unlink idempotency + Opt.None short-circuit
        assertFalse(db.exists(null, "follows", Map.of("follower_id", Opt.none(), "followed_id", u2)).unwrap());
        assertTrue(db.link(null, "follows", "follower_id", u1, "followed_id", u2).unwrap());
        assertFalse(db.link(null, "follows", "follower_id", u1, "followed_id", u2).unwrap());
        assertTrue(db.exists(null, "follows", Map.of("follower_id", u1, "followed_id", u2)).unwrap());

        // Articles with tag_list, ContainsTag, FollowedByUser, FavoritedByUsername, distinctStrings
        assertTrue(db.insert(null, "articles", mapOf(
                "id", a1, "slug", "rosetta-m5", "title", "Rosetta M5", "description", "d1",
                "body", "b1", "tag_list", List.of("wasm", "ai"), "author_id", u2, "author_username", "bob",
                "favorites_count", 0, "version", 1, "created_at", t1, "updated_at", t1)).isOk());
        assertTrue(db.insert(null, "articles", mapOf(
                "id", a2, "slug", "java-spring", "title", "Java Spring", "description", "d2",
                "body", "b2", "tag_list", List.of("jvm", "ai"), "author_id", u1, "author_username", "alice",
                "favorites_count", 0, "version", 1, "created_at", t2, "updated_at", t2)).isOk());

        assertEquals(List.of("ai", "jvm", "wasm"), db.distinctStrings("articles", "tag_list").unwrap());

        PageResult<Map<String, Object>> byTag = db.queryPage(
                "articles", Map.of("tag_list", new DbFilterPredicate.ContainsTag("wasm")), "created_at DESC, id ASC", 0, 10).unwrap();
        assertEquals(1, byTag.totalItems());
        assertEquals("rosetta-m5", byTag.items().get(0).get("slug"));

        PageResult<Map<String, Object>> feed = db.queryPage(
                "articles", Map.of("author_id", new DbFilterPredicate.FollowedByUser(u1)), "created_at DESC, id ASC", 0, 10).unwrap();
        assertEquals(1, feed.totalItems());
        assertEquals("rosetta-m5", feed.items().get(0).get("slug"));

        TxHandle tx = db.txBegin().unwrap();
        assertTrue(db.link(tx, "favorites", "user_id", u1, "article_id", a1).unwrap());
        assertEquals(1, db.count(tx, "favorites", Map.of("article_id", a1)).unwrap());
        assertTrue(db.txCommit(tx).unwrap());

        PageResult<Map<String, Object>> favPage = db.queryPage(
                "articles", Map.of("id", new DbFilterPredicate.FavoritedByUsername("alice")), "created_at DESC, id ASC", 0, 10).unwrap();
        assertEquals(1, favPage.totalItems());
        assertEquals("rosetta-m5", favPage.items().get(0).get("slug"));

        List<Map<String, Object>> list = db.queryList(null, "articles", Map.of("author_username", "bob"), "created_at ASC, id ASC").unwrap();
        assertEquals(1, list.size());

        assertEquals(1, db.deleteBy(null, "favorites", Map.of("article_id", a1)).unwrap());
        assertTrue(db.deleteById(null, "articles", a1).unwrap());
        assertTrue(db.unlink(null, "follows", "follower_id", u1, "followed_id", u2).unwrap());
        assertFalse(db.exists(null, "follows", Map.of("follower_id", u1, "followed_id", u2)).unwrap());
    }

    @Test
    void privacyScrubberPseudoStandardHttp401403LeakGuardAndLoomSpecificityRouting() throws Exception {
        PrivacyScrubber scrubber = new PrivacyScrubber("m5-test-hmac-key");
        Object diagPseudo = scrubber.scrubForDiagnostic("alice_user", Sensitivity.PSEUDO, Map.of());
        assertTrue(String.valueOf(diagPseudo).startsWith("hmac:"));
        Object capPseudo = scrubber.scrubForCapsule("alice_user", Sensitivity.PSEUDO, Map.of());
        assertNotEquals("alice_user", capPseudo);
        assertEquals("alice_user".length(), String.valueOf(capPseudo).length());

        StandardHttpPort http = new StandardHttpPort("/api/user", FixedClockPort.utc2026());
        HttpOut err401 = http.fail(401, "UNAUTHORIZED", "SECURITY",
                "Rejected eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig", List.of());
        ApiErrorResponse body401 = (ApiErrorResponse) err401.body();
        assertEquals("Authentication required", body401.message());
        assertFalse(body401.message().contains("eyJ"));

        HttpOut err403 = http.fail(403, "FORBIDDEN", "SECURITY",
                "Hash pbkdf2$abc$def mismatch", List.of());
        assertEquals("Access forbidden", ((ApiErrorResponse) err403.body()).message());

        ExtPortAdapter ext = ExtPortAdapter.builder("npm:demo@1.0.0")
                .op("boom", args -> {
                    throw new RuntimeException("failed at C:\\secret\\file.js with eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig\nstack");
                })
                .build();
        Outcome.Err<?> extErr = (Outcome.Err<?>) ext.call("boom", List.of());
        String msg = String.valueOf(extErr.fields().get("msg"));
        assertFalse(msg.contains("C:\\secret"));
        assertFalse(msg.contains("eyJ"));

        // LoomHttpServer route specificity: register /{slug} BEFORE /feed and verify /feed still wins!
        EvidenceVector ports = EvidenceVector.builder().http(http).clock(FixedClockPort.utc2026()).build();
        try (LoomHttpServer srv = LoomHttpServer.builder(ports)
                .port(0)
                .route("GET", "/api/articles/{slug}", "Article.Get",
                        (p, t, in) -> p.http().reply(200, Map.of("route", "slug")))
                .route("GET", "/api/articles/feed", "Article.Feed",
                        (p, t, in) -> p.http().reply(200, Map.of("route", "feed")))
                .build()
                .start()) {
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> rFeed = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + srv.boundPort() + "/api/articles/feed")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rFeed.statusCode());
            assertTrue(rFeed.body().contains("\"feed\""));

            HttpResponse<String> rSlug = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + srv.boundPort() + "/api/articles/my-post")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rSlug.statusCode());
            assertTrue(rSlug.body().contains("\"slug\""));
        }
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
