package dev.rosetta.realworld;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
        String dbName = "realworld_v1_it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("app.export.dir", () -> tempExportDir.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        http = HttpClient.newHttpClient();
    }

    @Test
    void full21EndpointRealWorldV1Lifecycle() throws Exception {
        // 1. Health
        assertThat(send("GET", "/health", null, null).statusCode()).isEqualTo(200);

        // 2-5. Users: Register, Duplicate 409, Login, Current, Update
        HttpResponse<String> regAlice = send("POST", "/api/users",
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice\",\"password\":\"S3cur3Pass!\"}", null);
        assertThat(regAlice.statusCode()).isEqualTo(201);
        String aliceToken = jsonMapper.readTree(regAlice.body()).path("token").asString();
        assertThat(aliceToken).isNotBlank();

        HttpResponse<String> regBob = send("POST", "/api/users",
                "{\"email\":\"bob@conduit.dev\",\"username\":\"bob\",\"password\":\"BobPass123!\"}", null);
        assertThat(regBob.statusCode()).isEqualTo(201);
        String bobToken = jsonMapper.readTree(regBob.body()).path("token").asString();

        assertThat(send("POST", "/api/users",
                "{\"email\":\"alice@conduit.dev\",\"username\":\"alice2\",\"password\":\"S3cur3Pass!\"}", null).statusCode())
                .isEqualTo(409);

        assertThat(send("POST", "/api/users/login",
                "{\"email\":\"alice@conduit.dev\",\"password\":\"S3cur3Pass!\"}", null).statusCode()).isEqualTo(200);
        assertThat(send("POST", "/api/users/login",
                "{\"email\":\"alice@conduit.dev\",\"password\":\"WrongPass!\"}", null).statusCode()).isEqualTo(401);

        assertThat(send("GET", "/api/user", null, null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/user", null, "Token " + aliceToken).statusCode()).isEqualTo(200);

        HttpResponse<String> updUser = send("PUT", "/api/user", "{\"bio\":\"Architect\"}", "Token " + aliceToken);
        assertThat(updUser.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(updUser.body()).path("bio").asString()).isEqualTo("Architect");

        // 6-8. Profiles: Get, Follow (422 self + 200), Unfollow
        assertThat(send("POST", "/api/profiles/alice/follow", null, "Token " + aliceToken).statusCode()).isEqualTo(422);
        HttpResponse<String> follow = send("POST", "/api/profiles/bob/follow", null, "Token " + aliceToken);
        assertThat(follow.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(follow.body()).path("following").asBoolean()).isTrue();
        HttpResponse<String> prof = send("GET", "/api/profiles/bob", null, "Token " + aliceToken);
        assertThat(jsonMapper.readTree(prof.body()).path("following").asBoolean()).isTrue();

        // 9-16. Articles, Feed, List, Get, Update, Favorite, Unfavorite, Delete
        HttpResponse<String> created = send("POST", "/api/articles",
                "{\"title\":\"Rosetta Level Two\",\"description\":\"Sub-linear\",\"body\":\"Hello world\",\"tagList\":[\"wasm\",\"ai\"]}",
                "Token " + bobToken);
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(jsonMapper.readTree(created.body()).path("slug").asString()).isEqualTo("rosetta-level-two");

        HttpResponse<String> fav = send("POST", "/api/articles/rosetta-level-two/favorite", null, "Token " + aliceToken);
        assertThat(fav.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(fav.body()).path("favoritesCount").asInt()).isEqualTo(1);

        HttpResponse<String> list = send("GET", "/api/articles?tag=wasm&author=bob&favorited=alice", null, null);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(list.body()).path("totalItems").asInt()).isEqualTo(1);

        HttpResponse<String> feed = send("GET", "/api/articles/feed?page=0&size=10", null, "Token " + aliceToken);
        assertThat(feed.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(feed.body()).path("totalItems").asInt()).isEqualTo(1);

        assertThat(send("GET", "/api/articles/rosetta-level-two", null, null).statusCode()).isEqualTo(200);

        // Update 403 non-author, 409 stale version, 200 ok
        assertThat(send("PUT", "/api/articles/rosetta-level-two",
                "{\"title\":\"Hijack\",\"description\":\"d\",\"body\":\"b\",\"tagList\":[\"ai\"],\"expectedVersion\":1}",
                "Token " + aliceToken).statusCode()).isEqualTo(403);
        assertThat(send("PUT", "/api/articles/rosetta-level-two",
                "{\"title\":\"Rosetta Level Two\",\"description\":\"d\",\"body\":\"b\",\"tagList\":[\"ai\"],\"expectedVersion\":9}",
                "Token " + bobToken).statusCode()).isEqualTo(409);
        HttpResponse<String> updArt = send("PUT", "/api/articles/rosetta-level-two",
                "{\"title\":\"Rosetta Level Two\",\"description\":\"Updated\",\"body\":\"Updated body\",\"tagList\":[\"wasm\",\"ai\"],\"expectedVersion\":1}",
                "Token " + bobToken);
        assertThat(updArt.statusCode()).isEqualTo(200);
        assertThat(jsonMapper.readTree(updArt.body()).path("version").asInt()).isEqualTo(2);

        // 17-19. Comments
        HttpResponse<String> cmt = send("POST", "/api/articles/rosetta-level-two/comments",
                "{\"body\":\"Nice!\"}", "Token " + aliceToken);
        assertThat(cmt.statusCode()).isEqualTo(201);
        String cmtId = jsonMapper.readTree(cmt.body()).path("id").asString();
        HttpResponse<String> cmtList = send("GET", "/api/articles/rosetta-level-two/comments", null, null);
        assertThat(jsonMapper.readTree(cmtList.body()).path("comments").size()).isEqualTo(1);
        assertThat(send("DELETE", "/api/articles/rosetta-level-two/comments/" + cmtId, null, "Token " + bobToken).statusCode())
                .isEqualTo(403);
        assertThat(send("DELETE", "/api/articles/rosetta-level-two/comments/" + cmtId, null, "Token " + aliceToken).statusCode())
                .isEqualTo(204);

        // 20. Tags
        HttpResponse<String> tags = send("GET", "/api/tags", null, null);
        assertThat(tags.statusCode()).isEqualTo(200);
        JsonNode tagArr = jsonMapper.readTree(tags.body()).path("tags");
        assertThat(List.of(tagArr.get(0).asString(), tagArr.get(1).asString())).containsExactly("ai", "wasm");

        // 21. Atomic File Export JSON
        HttpResponse<String> exp = send("POST", "/api/articles/rosetta-level-two/export", "{}", null);
        assertThat(exp.statusCode()).isEqualTo(200);
        assertThat(Files.isRegularFile(tempExportDir.resolve("article-rosetta-level-two.json"))).isTrue();

        // Unfavorite, Unfollow, Delete cascade
        assertThat(send("DELETE", "/api/articles/rosetta-level-two/favorite", null, "Token " + aliceToken).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/api/profiles/bob/follow", null, "Token " + aliceToken).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/api/articles/rosetta-level-two", null, "Token " + bobToken).statusCode()).isEqualTo(204);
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
