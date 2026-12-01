package dev.rosetta.bench01;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rosetta.bench01.domain.Currency;
import dev.rosetta.bench01.domain.RecordStatus;
import dev.rosetta.bench01.dto.ApiErrorResponse;
import dev.rosetta.bench01.dto.CreateRecordRequest;
import dev.rosetta.bench01.dto.ErrorCategory;
import dev.rosetta.bench01.dto.ExportFormat;
import dev.rosetta.bench01.dto.ExportRecordResponse;
import dev.rosetta.bench01.dto.FieldViolation;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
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
        String dbName = "bench01_m4_it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("app.export.dir", () -> tempExportDir.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        http = HttpClient.newHttpClient();
    }

    @Test
    void fullLifecycleMnt1CurrencyMnt2ArchivedGuardAndMnt3CsvSha256Export() throws Exception {
        HttpResponse<String> healthRes = send("GET", "/health", null, null);
        assertThat(healthRes.statusCode()).isEqualTo(200);
        HealthResponse health = jsonMapper.readValue(healthRes.body(), HealthResponse.class);
        assertThat(health.status()).isEqualTo("UP");

        // 1. POST /records with MNT-1 currency
        CreateRecordRequest createReq = new CreateRecordRequest(
                "IT-001", "Integration \"Alpha\", Q4", new BigDecimal("75.25"), Currency.EUR);
        HttpResponse<String> createRes = send("POST", "/records", jsonMapper.writeValueAsString(createReq), "application/json");
        assertThat(createRes.statusCode()).isEqualTo(201);
        RecordResponse created = jsonMapper.readValue(createRes.body(), RecordResponse.class);
        assertThat(created.status()).isEqualTo(RecordStatus.DRAFT);
        assertThat(created.currency()).isEqualTo(Currency.EUR);
        assertThat(created.version()).isEqualTo(1);
        assertThat(createRes.headers().firstValue("Location")).contains("/records/" + created.id());

        // MNT-1: Reject invalid currency ("JPY", "", missing) with 422 targeting currency
        for (String badCurrencyPayload : List.of(
                "{\"code\":\"IT-JPY\",\"title\":\"Bad\",\"amount\":10,\"currency\":\"JPY\"}",
                "{\"code\":\"IT-EMP\",\"title\":\"Bad\",\"amount\":10,\"currency\":\"\"}",
                "{\"code\":\"IT-MIS\",\"title\":\"Bad\",\"amount\":10}"
        )) {
            HttpResponse<String> badCurRes = send("POST", "/records", badCurrencyPayload, "application/json");
            assertThat(badCurRes.statusCode()).isEqualTo(422);
            ApiErrorResponse badCurErr = jsonMapper.readValue(badCurRes.body(), ApiErrorResponse.class);
            assertThat(badCurErr.code()).isEqualTo("VALIDATION_ERROR");
            assertThat(badCurErr.fieldErrors()).extracting(FieldViolation::field).contains("currency");
        }

        // Duplicate code -> 409
        HttpResponse<String> dupRes = send("POST", "/records", jsonMapper.writeValueAsString(createReq), "application/json");
        assertThat(dupRes.statusCode()).isEqualTo(409);
        ApiErrorResponse dupErr = jsonMapper.readValue(dupRes.body(), ApiErrorResponse.class);
        assertThat(dupErr.code()).isEqualTo("DUPLICATE_CODE");
        assertThat(dupErr.category()).isEqualTo(ErrorCategory.DB_CONSTRAINT);

        // Unknown field -> 422
        HttpResponse<String> unknownPropRes = send("POST", "/records",
                "{\"code\":\"IT-UNK\",\"title\":\"Unknown\",\"amount\":10,\"currency\":\"EUR\",\"extra\":true}", "application/json");
        assertThat(unknownPropRes.statusCode()).isEqualTo(422);

        // 2. GET /records/{id}
        HttpResponse<String> getRes = send("GET", "/records/" + created.id(), null, null);
        assertThat(getRes.statusCode()).isEqualTo(200);

        // 3. GET /records
        HttpResponse<String> listRes = send("GET", "/records?status=DRAFT&page=0&size=10", null, null);
        assertThat(listRes.statusCode()).isEqualTo(200);
        RecordPageResponse page = jsonMapper.readValue(listRes.body(), RecordPageResponse.class);
        assertThat(page.items()).extracting(RecordResponse::id).contains(created.id());

        // 4. PUT /records/{id} to ACTIVE (USD, v2), test stale lock (409), then transition to ARCHIVED (GBP, v3)
        UpdateRecordRequest toActive = new UpdateRecordRequest(
                "Integration \"Alpha\", Q4", new BigDecimal("90.50"), Currency.USD, RecordStatus.ACTIVE, 1);
        HttpResponse<String> putActiveRes = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(toActive), "application/json");
        assertThat(putActiveRes.statusCode()).isEqualTo(200);
        RecordResponse v2 = jsonMapper.readValue(putActiveRes.body(), RecordResponse.class);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(v2.currency()).isEqualTo(Currency.USD);
        assertThat(v2.status()).isEqualTo(RecordStatus.ACTIVE);

        // Stale expectedVersion=1 -> 409 OPTIMISTIC_LOCK_CONFLICT
        HttpResponse<String> staleRes = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(toActive), "application/json");
        assertThat(staleRes.statusCode()).isEqualTo(409);
        ApiErrorResponse lockErr = jsonMapper.readValue(staleRes.body(), ApiErrorResponse.class);
        assertThat(lockErr.code()).isEqualTo("OPTIMISTIC_LOCK_CONFLICT");
        assertThat(lockErr.category()).isEqualTo(ErrorCategory.CONCURRENCY);

        // Transition ACTIVE -> ARCHIVED (v2 -> v3) -> 200 OK
        UpdateRecordRequest toArchived = new UpdateRecordRequest(
                "Integration \"Alpha\", Q4", new BigDecimal("95.00"), Currency.GBP, RecordStatus.ARCHIVED, 2);
        HttpResponse<String> putArchRes = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(toArchived), "application/json");
        assertThat(putArchRes.statusCode()).isEqualTo(200);
        RecordResponse v3 = jsonMapper.readValue(putArchRes.body(), RecordResponse.class);
        assertThat(v3.version()).isEqualTo(3);
        assertThat(v3.status()).isEqualTo(RecordStatus.ARCHIVED);

        // MNT-2: Subsequent PUT on ARCHIVED record -> 409 ARCHIVED_RECORD_IMMUTABLE / INVARIANT
        UpdateRecordRequest mutateArchived = new UpdateRecordRequest(
                "Illegal Mutation", new BigDecimal("99.00"), Currency.EUR, RecordStatus.ACTIVE, 3);
        HttpResponse<String> archFailRes = send("PUT", "/records/" + created.id(), jsonMapper.writeValueAsString(mutateArchived), "application/json");
        assertThat(archFailRes.statusCode()).isEqualTo(409);
        ApiErrorResponse archErr = jsonMapper.readValue(archFailRes.body(), ApiErrorResponse.class);
        assertThat(archErr.code()).isEqualTo("ARCHIVED_RECORD_IMMUTABLE");
        assertThat(archErr.category()).isEqualTo(ErrorCategory.INVARIANT);

        // 5. MNT-3: POST /records/{id}/export JSON + CSV + checksumSha256 + XML rejection
        HttpResponse<String> expJsonRes = send("POST", "/records/" + created.id() + "/export", null, null);
        assertThat(expJsonRes.statusCode()).isEqualTo(200);
        ExportRecordResponse exportedJson = jsonMapper.readValue(expJsonRes.body(), ExportRecordResponse.class);
        assertThat(exportedJson.format()).isEqualTo(ExportFormat.JSON);
        Path jsonFile = tempExportDir.resolve(exportedJson.fileName());
        byte[] jsonBytes = Files.readAllBytes(jsonFile);
        assertThat((long) jsonBytes.length).isEqualTo(exportedJson.bytesWritten());
        assertThat(exportedJson.checksumSha256()).isEqualTo(sha256Hex(jsonBytes));

        HttpResponse<String> expCsvRes = send("POST", "/records/" + created.id() + "/export", "{\"format\":\"CSV\"}", "application/json");
        assertThat(expCsvRes.statusCode()).isEqualTo(200);
        ExportRecordResponse exportedCsv = jsonMapper.readValue(expCsvRes.body(), ExportRecordResponse.class);
        assertThat(exportedCsv.format()).isEqualTo(ExportFormat.CSV);
        Path csvFile = tempExportDir.resolve(exportedCsv.fileName());
        byte[] csvBytes = Files.readAllBytes(csvFile);
        assertThat((long) csvBytes.length).isEqualTo(exportedCsv.bytesWritten());
        assertThat(exportedCsv.checksumSha256()).isEqualTo(sha256Hex(csvBytes));
        String csvText = new String(csvBytes, StandardCharsets.UTF_8);
        String[] csvLines = csvText.trim().split("\\r?\\n");
        assertThat(csvLines).hasSize(2);
        assertThat(csvLines[0]).isEqualTo("id,code,title,amount,currency,status,version,createdAt,updatedAt,exportedAt");
        assertThat(csvLines[1]).contains("\"Integration \"\"Alpha\"\", Q4\"").contains(",GBP,ARCHIVED,3,");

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

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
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
