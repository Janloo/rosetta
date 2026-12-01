package dev.rosetta.bench01;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rosetta.bench01.domain.RecordStatus;
import dev.rosetta.bench01.dto.ApiErrorResponse;
import dev.rosetta.bench01.dto.CreateRecordRequest;
import dev.rosetta.bench01.dto.ErrorCategory;
import dev.rosetta.bench01.dto.ExportFormat;
import dev.rosetta.bench01.dto.ExportRecordResponse;
import dev.rosetta.bench01.dto.HealthResponse;
import dev.rosetta.bench01.dto.RecordPageResponse;
import dev.rosetta.bench01.dto.RecordResponse;
import dev.rosetta.bench01.dto.UpdateRecordRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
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
class Bench01IntegrationTest {

    @TempDir
    static Path tempExportDir;

    @LocalServerPort
    private int port;

    @Autowired
    private JsonMapper jsonMapper;

    private HttpClient http;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        String dbName = "bench01_it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("app.export.dir", () -> tempExportDir.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        http = HttpClient.newHttpClient();
    }

    @Test
    void fullLifecyclePaginationOptimisticLockAndAtomicExport() throws Exception {
        HttpResponse<String> healthRes = send("GET", "/health", null, null);
        assertThat(healthRes.statusCode()).isEqualTo(200);
        HealthResponse health = jsonMapper.readValue(healthRes.body(), HealthResponse.class);
        assertThat(health.status()).isEqualTo("UP");

        // 1. POST /records
        CreateRecordRequest createReq = new CreateRecordRequest("IT-001", "Integration Record", new BigDecimal("75.25"));
        HttpResponse<String> createRes = send("POST", "/records", jsonMapper.writeValueAsString(createReq), "application/json");
        assertThat(createRes.statusCode()).isEqualTo(201);
        RecordResponse created = jsonMapper.readValue(createRes.body(), RecordResponse.class);
        assertThat(created.status()).isEqualTo(RecordStatus.DRAFT);
        assertThat(created.version()).isEqualTo(1);
        assertThat(createRes.headers().firstValue("Location")).contains("/records/" + created.id());

        // Duplicate code -> 409
        HttpResponse<String> dupRes = send("POST", "/records", jsonMapper.writeValueAsString(createReq), "application/json");
        assertThat(dupRes.statusCode()).isEqualTo(409);
        ApiErrorResponse dupErr = jsonMapper.readValue(dupRes.body(), ApiErrorResponse.class);
        assertThat(dupErr.code()).isEqualTo("DUPLICATE_CODE");
        assertThat(dupErr.category()).isEqualTo(ErrorCategory.DB_CONSTRAINT);

        // Unknown field -> 422
        HttpResponse<String> unknownPropRes = send("POST", "/records",
                "{\"code\":\"IT-UNK\",\"title\":\"Unknown\",\"amount\":10,\"extra\":true}", "application/json");
        assertThat(unknownPropRes.statusCode()).isEqualTo(422);

        // 2. GET /records/{id}
        HttpResponse<String> getRes = send("GET", "/records/" + created.id(), null, null);
        assertThat(getRes.statusCode()).isEqualTo(200);

        // 3. GET /records
        HttpResponse<String> listRes = send("GET", "/records?status=DRAFT&page=0&size=10", null, null);
        assertThat(listRes.statusCode()).isEqualTo(200);
        RecordPageResponse page = jsonMapper.readValue(listRes.body(), RecordPageResponse.class);
        assertThat(page.items()).extracting(RecordResponse::id).contains(created.id());

        // 4. PUT /records/{id} to ARCHIVED, then update ARCHIVED record again (v0.1 allows it)
        UpdateRecordRequest toArchived = new UpdateRecordRequest("Archived Once", new BigDecimal("90.00"), RecordStatus.ARCHIVED, 1);
        HttpResponse<String> putRes1 = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(toArchived), "application/json");
        assertThat(putRes1.statusCode()).isEqualTo(200);
        RecordResponse v2 = jsonMapper.readValue(putRes1.body(), RecordResponse.class);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(v2.status()).isEqualTo(RecordStatus.ARCHIVED);

        // Stale expectedVersion=1 -> 409
        HttpResponse<String> staleRes = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(toArchived), "application/json");
        assertThat(staleRes.statusCode()).isEqualTo(409);
        ApiErrorResponse lockErr = jsonMapper.readValue(staleRes.body(), ApiErrorResponse.class);
        assertThat(lockErr.code()).isEqualTo("OPTIMISTIC_LOCK_CONFLICT");
        assertThat(lockErr.category()).isEqualTo(ErrorCategory.CONCURRENCY);

        // Update ARCHIVED record with matching version=2 -> 200 (v0.1 contract)
        UpdateRecordRequest updateArchived = new UpdateRecordRequest("Updated While Archived", new BigDecimal("95.00"), RecordStatus.ARCHIVED, 2);
        HttpResponse<String> putRes2 = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(updateArchived), "application/json");
        assertThat(putRes2.statusCode()).isEqualTo(200);
        RecordResponse v3 = jsonMapper.readValue(putRes2.body(), RecordResponse.class);
        assertThat(v3.version()).isEqualTo(3);

        // 5. POST /records/{id}/export (no body + XML rejection)
        HttpResponse<String> expRes = send("POST", "/records/" + created.id() + "/export", null, null);
        assertThat(expRes.statusCode()).isEqualTo(200);
        ExportRecordResponse exported = jsonMapper.readValue(expRes.body(), ExportRecordResponse.class);
        assertThat(exported.format()).isEqualTo(ExportFormat.JSON);
        Path exportedFile = tempExportDir.resolve(exported.fileName());
        assertThat(Files.exists(exportedFile)).isTrue();
        assertThat(Files.size(exportedFile)).isEqualTo(exported.bytesWritten());

        HttpResponse<String> xmlRes = send("POST", "/records/" + created.id() + "/export", "{\"format\":\"XML\"}", "application/json");
        assertThat(xmlRes.statusCode()).isEqualTo(422);

        // 6. DELETE /records/{id}
        HttpResponse<String> delRes = send("DELETE", "/records/" + created.id(), null, null);
        assertThat(delRes.statusCode()).isEqualTo(204);
        assertThat(delRes.body()).isEmpty();

        HttpResponse<String> afterDel = send("GET", "/records/" + created.id(), null, null);
        assertThat(afterDel.statusCode()).isEqualTo(404);
    }

    @Test
    void openApiDocsExposesTypedZeroAnySchemas() throws Exception {
        HttpResponse<String> apiDocsRes = send("GET", "/v3/api-docs", null, null);
        assertThat(apiDocsRes.statusCode()).isEqualTo(200);
        JsonNode doc = jsonMapper.readTree(apiDocsRes.body());
        assertThat(doc.path("paths").has("/records")).isTrue();
        assertThat(doc.path("paths").has("/records/{id}")).isTrue();
        assertThat(doc.path("paths").has("/records/{id}/export")).isTrue();

        JsonNode schemas = doc.path("components").path("schemas");
        for (Map.Entry<String, JsonNode> entry : schemas.properties()) {
            JsonNode schema = entry.getValue();
            if ("object".equals(schema.path("type").asString(""))) {
                assertThat(schema.path("properties").size())
                        .as("Schema %s must define explicit properties", entry.getKey())
                        .isGreaterThan(0);
                assertThat(schema.path("additionalProperties").asBoolean(false))
                        .as("Schema %s must not allow additionalProperties: true", entry.getKey())
                        .isFalse();
            }
        }
    }

    private HttpResponse<String> send(String method, String path, String body, String contentType)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        builder.method(method, publisher);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
