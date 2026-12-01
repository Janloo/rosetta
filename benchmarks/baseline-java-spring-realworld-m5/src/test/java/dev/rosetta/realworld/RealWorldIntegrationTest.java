package dev.rosetta.realworld;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RealWorldIntegrationTest {

    @TempDir
    static Path tempExportDir;

    @LocalServerPort
    private int port;

    @Autowired
    private JsonMapper jsonMapper;

    private HttpClient http;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        String dbName = "realworld_v2_it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("app.export.dir", () -> tempExportDir.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        http = HttpClient.newHttpClient();
    }

    @Test
    void full21EndpointRealWorldV2LifecycleWithRwMnt1To3() throws Exception {
        // 1. Health
        assertThat(send("GET", "/health", null, null).statusCode()).isEqualTo(200);

        // 2-5. Users
        HttpResponse<String> regAlice = send("POST", "/api/users",
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice\",\"password\":\"S3cur3Pass!\"}", null);
        assertThat(regAlice.statusCode()).isEqualTo(201);
        String aliceToken = jsonMapper.readTree(regAlice.body()).path("token").asString();

        HttpResponse<String> regBob = send("POST", "/api/users",
                "{\"email\":\"bob@conduit.dev\",\"username\":\"bob\",\"password\":\"BobPass123!\"}", null);
        assertThat(regBob.statusCode()).isEqualTo(201);
        String bobToken = jsonMapper.readTree(regBob.body()).path("token").asString();

        assertThat(send("POST", "/api/users",
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice2\",\"password\":\"S3cur3Pass!\"}", null).statusCode())
                .isEqualTo(409);
        assertThat(send("POST", "/api/users/login",
                "{\"email\":\"alice@conduit.dev\",\"password\":\"S3cur3Pass!\"}", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/user", null, "Token " + aliceToken).statusCode()).isEqualTo(200);
        assertThat(send("PUT", "/api/user", "{\"bio\":\"Architect\"}", "Token " + aliceToken).statusCode()).isEqualTo(200);

        // 6-8. Profiles
        assertThat(send("POST", "/api/profiles/alice/follow", null, "Token " + aliceToken).statusCode()).isEqualTo(422);
        assertThat(send("POST", "/api/profiles/bob/follow", null, "Token " + aliceToken).statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(send("GET", "/api/profiles/bob", null, "Token " + aliceToken).body())
                .path("following").asBoolean()).isTrue();

        // 9. Article create + RW-MNT-1 readingTimeMinutes (401 words => 3 min)
        String longBody = "word ".repeat(401).trim();
        HttpResponse<String> created = send("POST", "/api/articles",
                "{\"title\":\"Rosetta Level Two\",\"description\":\"Sub-linear\",\"body\":\"" + longBody + "\",\"tagList\":[\"wasm\",\"ai\"]}",
                "Token " + bobToken);
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode createdJson = jsonMapper.readTree(created.body());
        assertThat(createdJson.path("slug").asString()).isEqualTo("rosetta-level-two");
        assertThat(createdJson.path("readingTimeMinutes").asInt()).isEqualTo(3);
        assertThat(createdJson.path("locked").asBoolean()).isFalse();

        // 10-12, 15. Favorite, List, Feed, Get
        assertThat(jsonMapper.readTree(send("POST", "/api/articles/rosetta-level-two/favorite", null, "Token " + aliceToken).body())
                .path("favoritesCount").asInt()).isEqualTo(1);
        assertThat(jsonMapper.readTree(send("GET", "/api/articles?tag=wasm&author=bob&favorited=alice", null, null).body())
                .path("totalItems").asInt()).isEqualTo(1);
        assertThat(jsonMapper.readTree(send("GET", "/api/articles/feed?page=0&size=10", null, "Token " + aliceToken).body())
                .path("totalItems").asInt()).isEqualTo(1);
        assertThat(send("GET", "/api/articles/rosetta-level-two", null, null).statusCode()).isEqualTo(200);

        // 17-19. Comments before lock
        HttpResponse<String> cmt = send("POST", "/api/articles/rosetta-level-two/comments",
                "{\"body\":\"Nice!\"}", "Token " + aliceToken);
        assertThat(cmt.statusCode()).isEqualTo(201);
        String cmtId = jsonMapper.readTree(cmt.body()).path("id").asString();
        assertThat(jsonMapper.readTree(send("GET", "/api/articles/rosetta-level-two/comments", null, null).body())
                .path("comments").size()).isEqualTo(1);
        assertThat(send("DELETE", "/api/articles/rosetta-level-two/comments/" + cmtId, null, "Token " + aliceToken).statusCode())
                .isEqualTo(204);

        // 13. Update + RW-MNT-1 recompute + RW-MNT-2 lock
        HttpResponse<String> updArt = send("PUT", "/api/articles/rosetta-level-two",
                "{\"title\":\"Rosetta Level Two\",\"description\":\"Locked\",\"body\":\"Short body\",\"tagList\":[\"wasm\",\"ai\"],\"expectedVersion\":1,\"locked\":true}",
                "Token " + bobToken);
        assertThat(updArt.statusCode()).isEqualTo(200);
        JsonNode updJson = jsonMapper.readTree(updArt.body());
        assertThat(updJson.path("version").asInt()).isEqualTo(2);
        assertThat(updJson.path("readingTimeMinutes").asInt()).isEqualTo(1);
        assertThat(updJson.path("locked").asBoolean()).isTrue();

        // RW-MNT-2: Subsequent PUT and POST /comments MUST fail with 409 ARTICLE_LOCKED
        HttpResponse<String> updLocked = send("PUT", "/api/articles/rosetta-level-two",
                "{\"title\":\"Rosetta Level Two\",\"description\":\"Blocked\",\"body\":\"x\",\"tagList\":[\"ai\"],\"expectedVersion\":2}",
                "Token " + bobToken);
        assertThat(updLocked.statusCode()).isEqualTo(409);
        assertThat(jsonMapper.readTree(updLocked.body()).path("code").asString()).isEqualTo("ARTICLE_LOCKED");
        assertThat(jsonMapper.readTree(updLocked.body()).path("category").asString()).isEqualTo("INVARIANT");

        HttpResponse<String> cmtLocked = send("POST", "/api/articles/rosetta-level-two/comments",
                "{\"body\":\"blocked comment\"}", "Token " + aliceToken);
        assertThat(cmtLocked.statusCode()).isEqualTo(409);
        assertThat(jsonMapper.readTree(cmtLocked.body()).path("code").asString()).isEqualTo("ARTICLE_LOCKED");

        // 20. Tags
        JsonNode tagArr = jsonMapper.readTree(send("GET", "/api/tags", null, null).body()).path("tags");
        assertThat(List.of(tagArr.get(0).asString(), tagArr.get(1).asString())).containsExactly("ai", "wasm");

        // 21. RW-MNT-3 Export JSON & MARKDOWN + SHA-256
        HttpResponse<String> expJson = send("POST", "/api/articles/rosetta-level-two/export", "{}", null);
        assertThat(expJson.statusCode()).isEqualTo(200);
        JsonNode expJsonNode = jsonMapper.readTree(expJson.body());
        byte[] jsonDiskBytes = Files.readAllBytes(tempExportDir.resolve("article-rosetta-level-two.json"));
        assertThat(expJsonNode.path("checksumSha256").asString()).isEqualTo(sha256Hex(jsonDiskBytes));

        HttpResponse<String> expMd = send("POST", "/api/articles/rosetta-level-two/export",
                "{\"format\":\"MARKDOWN\"}", null);
        assertThat(expMd.statusCode()).isEqualTo(200);
        JsonNode expMdNode = jsonMapper.readTree(expMd.body());
        assertThat(expMdNode.path("format").asString()).isEqualTo("MARKDOWN");
        assertThat(expMdNode.path("fileName").asString()).isEqualTo("article-rosetta-level-two.md");
        byte[] mdDiskBytes = Files.readAllBytes(tempExportDir.resolve("article-rosetta-level-two.md"));
        assertThat(expMdNode.path("checksumSha256").asString()).isEqualTo(sha256Hex(mdDiskBytes));
        String mdText = new String(mdDiskBytes, StandardCharsets.UTF_8);
        assertThat(mdText).contains("tags: [ai, wasm]", "locked: true", "readingTimeMinutes: 1", "# Rosetta Level Two");

        // 16, 8, 14. Unfavorite, Unfollow, Delete cascade
        assertThat(send("DELETE", "/api/articles/rosetta-level-two/favorite", null, "Token " + aliceToken).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/api/profiles/bob/follow", null, "Token " + aliceToken).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/api/articles/rosetta-level-two", null, "Token " + bobToken).statusCode()).isEqualTo(204);
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private HttpResponse<String> send(String method, String path, String body, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
