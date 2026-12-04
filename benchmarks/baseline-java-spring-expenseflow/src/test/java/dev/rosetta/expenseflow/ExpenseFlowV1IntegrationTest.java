package dev.rosetta.expenseflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.rosetta.expenseflow.config.AppProperties;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ApiErrorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.AuthOperatorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ClaimStatus;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.CostCenterResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseCategory;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ExpenseClaimResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.VoucherFormat;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.VoucherResponse;
import dev.rosetta.expenseflow.exception.DomainException;
import dev.rosetta.expenseflow.service.VoucherWriterService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExpenseFlowV1IntegrationTest {

    private static final String ALICE_IBAN = "IT60X0542811101000000123456";
    private static final String BOB_IBAN = "DE89370400440532013000";
    private static final String CAROL_IBAN = "FR7630006000011234567890189";
    private static final String DAVE_IBAN = "ES9121000418450200051332";
    private static final String BAD_IBAN_PROBE = "BAD-IBAN-SECRET-PROBE-999";
    private static final String BAD_PASS_PROBE = "Sh0rt!";

    @TempDir
    static Path exportDir;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("app.export.dir", () -> exportDir.toString());
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:expenseflow_v1_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    private record HttpResult(int status, String body) {}

    @Test
    void fullExpenseFlowV1LifecycleRbacOptimisticLockAndGdprZeroLeak() throws Exception {
        // 0. Health check
        HttpResult health = send("GET", "/health", null, null, "Bearer");
        assertThat(health.status()).isEqualTo(200);
        assertThat(json(health.body()).get("status").asString()).isEqualTo("UP");

        // 1. Register operators + duplicate 409 + validation 422 (GDPR zero-leak) + unknown field 422
        AuthOperatorResponse alice = register("alice@expenseflow.io", "Alice Rossi", "EMPLOYEE", ALICE_IBAN, "AlicePass123!");
        AuthOperatorResponse bob = register("bob@expenseflow.io", "Bob Verdi", "APPROVER", BOB_IBAN, "BobApprover99!");
        AuthOperatorResponse carol = register("carol@expenseflow.io", "Carol Bianchi", "EMPLOYEE", CAROL_IBAN, "CarolPass456!");
        AuthOperatorResponse dave = register("dave@expenseflow.io", "Dave Neri", "APPROVER", DAVE_IBAN, "DaveApprover77!");

        HttpResult dupOp = postJson("/api/operators", Map.of(
                "email", "alice@expenseflow.io",
                "fullName", "Alice Clone",
                "role", "EMPLOYEE",
                "iban", ALICE_IBAN,
                "password", "AlicePass123!"
        ), null);
        assertError(dupOp, 409, "DUPLICATE_OPERATOR", "DB_CONSTRAINT");

        HttpResult badOp = postJson("/api/operators", Map.of(
                "email", "not-an-email",
                "fullName", "   ",
                "role", "EMPLOYEE",
                "iban", BAD_IBAN_PROBE,
                "password", BAD_PASS_PROBE
        ), null);
        ApiErrorResponse badOpErr = assertError(badOp, 422, "VALIDATION_ERROR", "VALIDATION");
        assertThat(badOpErr.fieldErrors()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(badOp.body()).doesNotContain("rejectedValue", BAD_IBAN_PROBE, BAD_PASS_PROBE);

        HttpResult extraField = postJson("/api/operators", Map.of(
                "email", "extra@expenseflow.io",
                "fullName", "Extra Field",
                "role", "EMPLOYEE",
                "iban", ALICE_IBAN,
                "password", "AlicePass123!",
                "isAdmin", true
        ), null);
        assertError(extraField, 422, "VALIDATION_ERROR", "VALIDATION");

        // Malformed JSON / array / empty body -> 400 BAD_REQUEST
        assertError(send("POST", "/api/operators", "{\"email\":\"broken", null, "Bearer"), 400, "BAD_REQUEST", "CONTRACT");
        assertError(send("POST", "/api/operators", "[1,2,3]", null, "Bearer"), 400, "BAD_REQUEST", "CONTRACT");
        assertError(send("POST", "/api/claims", "", alice.token(), "Bearer"), 400, "BAD_REQUEST", "CONTRACT");

        // 2. Login + 401 on wrong password & unknown email
        HttpResult loginOk = postJson("/api/auth/login", Map.of(
                "email", "alice@expenseflow.io",
                "password", "AlicePass123!"
        ), null);
        assertThat(loginOk.status()).isEqualTo(200);
        assertZeroLeak(loginOk.body());
        AuthOperatorResponse loggedAlice = objectMapper.readValue(loginOk.body(), AuthOperatorResponse.class);
        assertThat(loggedAlice.id()).isEqualTo(alice.id());

        assertError(postJson("/api/auth/login", Map.of(
                "email", "alice@expenseflow.io",
                "password", "WrongPassword99!"
        ), null), 401, "INVALID_CREDENTIALS", "SECURITY");

        assertError(postJson("/api/auth/login", Map.of(
                "email", "nobody@expenseflow.io",
                "password", "AlicePass123!"
        ), null), 401, "INVALID_CREDENTIALS", "SECURITY");

        // 3. Cost centers RBAC (401/403/422 float-as-int/201/409) & Bearer/Token schemes
        assertError(send("GET", "/api/cost-centers", null, null, "Bearer"), 401, "UNAUTHORIZED", "SECURITY");

        assertError(postJson("/api/cost-centers", Map.of(
                "code", "ENG-2026",
                "name", "Engineering R&D",
                "maxClaimCents", 300_000
        ), alice.token()), 403, "FORBIDDEN_ROLE", "SECURITY");

        assertError(send("POST", "/api/cost-centers",
                "{\"code\":\"BAD-FLOAT\",\"name\":\"Float Dept\",\"maxClaimCents\":1500.5}",
                bob.token(), "Bearer"), 422, "VALIDATION_ERROR", "VALIDATION");

        HttpResult ccSales = postJson("/api/cost-centers", Map.of(
                "code", "SALES-2026",
                "name", "Global Sales",
                "maxClaimCents", 150_000
        ), bob.token());
        assertThat(ccSales.status()).isEqualTo(201);
        CostCenterResponse salesCc = objectMapper.readValue(ccSales.body(), CostCenterResponse.class);
        assertThat(salesCc.active()).isTrue();

        HttpResult ccEng = send("POST", "/api/cost-centers",
                objectMapper.writeValueAsString(Map.of(
                        "code", "ENG-2026",
                        "name", "Engineering R&D",
                        "maxClaimCents", 300_000
                )),
                bob.token(), "Token");
        assertThat(ccEng.status()).isEqualTo(201);

        HttpResult ccLegacy = postJson("/api/cost-centers", Map.of(
                "code", "LEGACY-2024",
                "name", "Closed Legacy Program",
                "maxClaimCents", 50_000,
                "active", false
        ), bob.token());
        assertThat(ccLegacy.status()).isEqualTo(201);
        assertThat(objectMapper.readValue(ccLegacy.body(), CostCenterResponse.class).active()).isFalse();

        assertError(postJson("/api/cost-centers", Map.of(
                "code", "ENG-2026",
                "name", "Dup",
                "maxClaimCents", 200_000
        ), bob.token()), 409, "DUPLICATE_COST_CENTER", "DB_CONSTRAINT");

        HttpResult listAllCc = send("GET", "/api/cost-centers?page=0&size=10", null, alice.token(), "Bearer");
        assertThat(listAllCc.status()).isEqualTo(200);
        JsonNode ccPage = json(listAllCc.body());
        assertThat(ccPage.get("totalItems").asLong()).isEqualTo(3);
        assertThat(ccPage.get("totalPages").asInt()).isEqualTo(1);
        List<String> ccCodes = new ArrayList<>();
        ccPage.get("items").forEach(n -> ccCodes.add(n.get("code").asString()));
        assertThat(ccCodes).containsExactly("ENG-2026", "LEGACY-2024", "SALES-2026");

        // Empty page check: totalItems == 0 -> totalPages == 0
        HttpResult emptyClaims = send("GET", "/api/claims?status=APPROVED", null, alice.token(), "Bearer");
        assertThat(emptyClaims.status()).isEqualTo(200);
        assertThat(json(emptyClaims.body()).get("totalItems").asLong()).isZero();
        assertThat(json(emptyClaims.body()).get("totalPages").asInt()).isZero();

        HttpResult activeCc = send("GET", "/api/cost-centers?active=true", null, alice.token(), "Bearer");
        assertThat(activeCc.status()).isEqualTo(200);
        assertThat(json(activeCc.body()).get("totalItems").asLong()).isEqualTo(2);
        List<String> activeCodes = new ArrayList<>();
        json(activeCc.body()).get("items").forEach(n -> activeCodes.add(n.get("code").asString()));
        assertThat(activeCodes).containsExactly("ENG-2026", "SALES-2026");

        // Invalid JWT / wrong scheme -> 401 UNAUTHORIZED
        assertError(send("GET", "/api/cost-centers", null, "tampered.jwt.token", "Bearer"),
                401, "UNAUTHORIZED", "SECURITY");
        assertError(send("GET", "/api/cost-centers", null, bob.token(), "Basic"),
                401, "UNAUTHORIZED", "SECURITY");

        // 4. Create claims + guards
        assertError(postJson("/api/claims", Map.of(
                "costCenterCode", "NOPE-999",
                "title", "Flight",
                "category", "TRAVEL",
                "amountCents", 10_000
        ), alice.token()), 404, "COST_CENTER_NOT_FOUND", "NOT_FOUND");

        assertError(postJson("/api/claims", Map.of(
                "costCenterCode", "LEGACY-2024",
                "title", "Old Taxi",
                "category", "TRAVEL",
                "amountCents", 5_000
        ), alice.token()), 409, "INACTIVE_COST_CENTER", "INVARIANT");

        assertError(postJson("/api/claims", Map.of(
                "costCenterCode", "ENG-2026",
                "title", "Luxury Jet",
                "category", "TRAVEL",
                "amountCents", 300_001
        ), alice.token()), 422, "EXCEEDS_COST_CENTER_CAP", "INVARIANT");

        ExpenseClaimResponse claim1 = createClaim(alice.token(), "ENG-2026", "KubeCon Flight", ExpenseCategory.TRAVEL, 120_000);
        Thread.sleep(10);
        ExpenseClaimResponse claim2 = createClaim(carol.token(), "SALES-2026", "Airport Espresso", ExpenseCategory.MEALS, 400);
        Thread.sleep(10);
        ExpenseClaimResponse daveClaim = createClaim(dave.token(), "ENG-2026", "USB-C Dock", ExpenseCategory.HARDWARE, 80_000);

        assertThat(claim1.status()).isEqualTo(ClaimStatus.DRAFT);
        assertThat(claim1.version()).isEqualTo(1L);
        assertThat(claim1.reimbursableCents()).isEqualTo(120_000);
        assertThat(claim2.reimbursableCents()).isZero();
        Thread.sleep(10);
        ExpenseClaimResponse mealDeductible = createClaim(alice.token(), "ENG-2026", "Client Working Lunch, Milan", ExpenseCategory.MEALS, 1_800);
        assertThat(mealDeductible.reimbursableCents()).isEqualTo(1_300);

        // 5. List & Get & bad query/path params
        HttpResult listClaims = send("GET", "/api/claims?page=0&size=10", null, alice.token(), "Bearer");
        assertThat(listClaims.status()).isEqualTo(200);
        List<UUID> claimIds = new ArrayList<>();
        json(listClaims.body()).get("items").forEach(n -> claimIds.add(UUID.fromString(n.get("id").asString())));
        assertThat(claimIds).containsExactly(mealDeductible.id(), daveClaim.id(), claim2.id(), claim1.id());

        HttpResult aliceClaims = send("GET",
                "/api/claims?claimantId=" + alice.id() + "&costCenterCode=ENG-2026&status=DRAFT",
                null, alice.token(), "Bearer");
        assertThat(aliceClaims.status()).isEqualTo(200);
        assertThat(json(aliceClaims.body()).get("totalItems").asLong()).isEqualTo(2);

        HttpResult getOne = send("GET", "/api/claims/" + claim1.id(), null, alice.token(), "Bearer");
        assertThat(getOne.status()).isEqualTo(200);
        assertThat(json(getOne.body()).get("id").asString()).isEqualTo(claim1.id().toString());
        assertThat(json(getOne.body()).has("approverId")).isTrue();
        assertThat(json(getOne.body()).get("approverId").isNull()).isTrue();

        assertError(send("GET", "/api/claims/00000000-0000-0000-0000-000000000999", null, alice.token(), "Bearer"),
                404, "CLAIM_NOT_FOUND", "NOT_FOUND");
        assertError(send("GET", "/api/claims/not-a-valid-uuid", null, alice.token(), "Bearer"),
                400, "BAD_REQUEST", "CONTRACT");
        assertError(send("GET", "/api/claims?status=UNKNOWN_STATUS", null, alice.token(), "Bearer"),
                400, "BAD_REQUEST", "CONTRACT");
        assertError(send("GET", "/api/claims?page=-1", null, alice.token(), "Bearer"),
                422, "VALIDATION_ERROR", "VALIDATION");
        assertError(send("DELETE", "/api/claims/" + claim1.id(), null, alice.token(), "Bearer"),
                405, "METHOD_NOT_ALLOWED", "CONTRACT");
        assertError(send("GET", "/api/unknown-endpoint", null, alice.token(), "Bearer"),
                404, "NOT_FOUND", "NOT_FOUND");

        // 6. PUT claim guards + concurrent optimistic lock race
        assertError(putJson("/api/claims/" + claim1.id(), Map.of(
                "title", "Tampered",
                "category", "TRAVEL",
                "amountCents", 10_000,
                "expectedVersion", 1
        ), carol.token()), 403, "FORBIDDEN_NOT_OWNER", "SECURITY");

        assertError(putJson("/api/claims/" + claim1.id(), Map.of(
                "title", "Over Cap",
                "category", "TRAVEL",
                "amountCents", 400_000,
                "expectedVersion", 1
        ), alice.token()), 422, "EXCEEDS_COST_CENTER_CAP", "INVARIANT");

        assertError(putJson("/api/claims/" + claim1.id(), Map.of(
                "title", "Stale",
                "category", "TRAVEL",
                "amountCents", 125_000,
                "expectedVersion", 99
        ), alice.token()), 409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY");

        HttpResult upd1 = putJson("/api/claims/" + claim1.id(), Map.of(
                "title", "Team Dinner Updated",
                "category", "MEALS",
                "amountCents", 2_500,
                "expectedVersion", 1
        ), alice.token());
        assertThat(upd1.status()).isEqualTo(200);
        ExpenseClaimResponse upd1Dto = objectMapper.readValue(upd1.body(), ExpenseClaimResponse.class);
        assertThat(upd1Dto.version()).isEqualTo(2L);
        assertThat(upd1Dto.reimbursableCents()).isEqualTo(2_000);

        List<HttpResult> raceResults = runConcurrentPuts(claim1.id(), alice.token(), 2L, 6);
        List<HttpResult> winners = raceResults.stream().filter(r -> r.status() == 200).toList();
        List<HttpResult> conflicts = raceResults.stream().filter(r -> r.status() == 409).toList();
        assertThat(winners).hasSize(1);
        assertThat(conflicts).hasSize(5);
        for (HttpResult conflict : conflicts) {
            assertError(conflict, 409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY");
        }
        ExpenseClaimResponse claim1AfterRace = objectMapper.readValue(winners.getFirst().body(), ExpenseClaimResponse.class);
        assertThat(claim1AfterRace.version()).isEqualTo(3L);
        assertThat(claim1AfterRace.reimbursableCents()).isEqualTo(claim1AfterRace.amountCents());

        // 7. Submit, workflow guards, self-approval 403, decide
        assertError(send("POST", "/api/claims/" + claim1.id() + "/voucher", null, alice.token(), "Bearer"),
                409, "CLAIM_NOT_APPROVED", "INVARIANT");
        assertError(postJson("/api/claims/" + claim1.id() + "/submit", Map.of("expectedVersion", 3), carol.token()),
                403, "FORBIDDEN_NOT_OWNER", "SECURITY");
        assertError(postJson("/api/claims/" + claim1.id() + "/decide", Map.of(
                "action", "APPROVE",
                "decisionNote", "Too early",
                "expectedVersion", 3
        ), bob.token()), 409, "INVALID_STATE_TRANSITION", "INVARIANT");

        HttpResult sub1 = postJson("/api/claims/" + claim1.id() + "/submit", Map.of("expectedVersion", 3), alice.token());
        assertThat(sub1.status()).isEqualTo(200);
        ExpenseClaimResponse submitted1 = objectMapper.readValue(sub1.body(), ExpenseClaimResponse.class);
        assertThat(submitted1.status()).isEqualTo(ClaimStatus.SUBMITTED);
        assertThat(submitted1.version()).isEqualTo(4L);

        assertError(putJson("/api/claims/" + claim1.id(), Map.of(
                "title", "Post submit",
                "category", "LODGING",
                "amountCents", 100_000,
                "expectedVersion", 4
        ), alice.token()), 409, "CLAIM_NOT_EDITABLE", "INVARIANT");

        assertError(postJson("/api/claims/" + claim1.id() + "/submit", Map.of("expectedVersion", 4), alice.token()),
                409, "INVALID_STATE_TRANSITION", "INVARIANT");

        assertThat(postJson("/api/claims/" + claim2.id() + "/submit", Map.of("expectedVersion", 1), carol.token()).status())
                .isEqualTo(200);
        assertThat(postJson("/api/claims/" + daveClaim.id() + "/submit", Map.of("expectedVersion", 1), dave.token()).status())
                .isEqualTo(200);
        assertThat(postJson("/api/claims/" + mealDeductible.id() + "/submit", Map.of("expectedVersion", 1), alice.token()).status())
                .isEqualTo(200);

        assertError(postJson("/api/claims/" + claim1.id() + "/decide", Map.of(
                "action", "APPROVE",
                "decisionNote", "Colleague",
                "expectedVersion", 4
        ), carol.token()), 403, "FORBIDDEN_ROLE", "SECURITY");

        assertError(postJson("/api/claims/" + daveClaim.id() + "/decide", Map.of(
                "action", "APPROVE",
                "decisionNote", "Self approve",
                "expectedVersion", 2
        ), dave.token()), 403, "SELF_APPROVAL_FORBIDDEN", "SECURITY");

        HttpResult app1 = postJson("/api/claims/" + claim1.id() + "/decide", Map.of(
                "action", "APPROVE",
                "decisionNote", "Hotel invoice verified",
                "expectedVersion", 4
        ), bob.token());
        assertThat(app1.status()).isEqualTo(200);
        ExpenseClaimResponse approved1 = objectMapper.readValue(app1.body(), ExpenseClaimResponse.class);
        assertThat(approved1.status()).isEqualTo(ClaimStatus.APPROVED);
        assertThat(approved1.approverId()).isEqualTo(bob.id());

        HttpResult appMeal = postJson("/api/claims/" + mealDeductible.id() + "/decide", Map.of(
                "action", "APPROVE",
                "decisionNote", "Lunch receipt verified",
                "expectedVersion", 2
        ), bob.token());
        assertThat(appMeal.status()).isEqualTo(200);

        HttpResult rej2 = postJson("/api/claims/" + claim2.id() + "/decide", Map.of(
                "action", "REJECT",
                "decisionNote", "Below policy",
                "expectedVersion", 2
        ), bob.token());
        assertThat(rej2.status()).isEqualTo(200);
        assertThat(objectMapper.readValue(rej2.body(), ExpenseClaimResponse.class).status()).isEqualTo(ClaimStatus.REJECTED);

        assertError(postJson("/api/claims/" + claim1.id() + "/decide", Map.of(
                "action", "REJECT",
                "decisionNote", "Changed mind",
                "expectedVersion", approved1.version()
        ), bob.token()), 409, "INVALID_STATE_TRANSITION", "INVARIANT");

        assertError(send("POST", "/api/claims/" + claim2.id() + "/voucher", null, carol.token(), "Bearer"),
                409, "CLAIM_NOT_APPROVED", "INVARIANT");

        // 8. Atomic voucher write (v2 JSON + CSV + SHA256 + 409 anti-duplicate) + zero PII leak
        assertError(send("POST", "/api/claims/" + claim1.id() + "/voucher", "{\"format\":\"XML\"}", alice.token(), "Bearer"),
                422, "VALIDATION_ERROR", "VALIDATION");
        assertError(send("POST", "/api/claims/" + claim1.id() + "/voucher", "{\"format\":\"JSON\",\"extra\":1}", alice.token(), "Bearer"),
                422, "VALIDATION_ERROR", "VALIDATION");
        assertError(send("POST", "/api/claims/" + claim1.id() + "/voucher", "{\"format\":\"broken", alice.token(), "Bearer"),
                400, "BAD_REQUEST", "CONTRACT");

        HttpResult voucherRes = send("POST", "/api/claims/" + claim1.id() + "/voucher", null, alice.token(), "Bearer");
        assertThat(voucherRes.status()).isEqualTo(200);
        VoucherResponse voucher = objectMapper.readValue(voucherRes.body(), VoucherResponse.class);
        assertThat(voucher.claimId()).isEqualTo(claim1.id());
        assertThat(voucher.format()).isEqualTo(VoucherFormat.JSON);
        assertThat(voucher.fileName()).isEqualTo("voucher-" + claim1.id() + ".json");
        assertThat(voucher.checksumSha256()).matches("^[0-9a-f]{64}$");

        Path diskFile = exportDir.resolve(voucher.fileName());
        assertThat(Files.exists(diskFile)).isTrue();
        byte[] diskBytes = Files.readAllBytes(diskFile);
        assertThat(diskBytes.length).isEqualTo((int) voucher.bytesWritten());
        assertThat(sha256Hex(diskBytes)).isEqualTo(voucher.checksumSha256());
        String diskJson = new String(diskBytes, StandardCharsets.UTF_8);
        assertZeroLeak(diskJson);
        assertThat(json(diskJson).get("voucherIssued").asBoolean()).isTrue();

        HttpResult afterVoucher1 = send("GET", "/api/claims/" + claim1.id(), null, alice.token(), "Bearer");
        assertThat(afterVoucher1.status()).isEqualTo(200);
        assertThat(json(afterVoucher1.body()).get("voucherIssued").asBoolean()).isTrue();

        assertError(postJson("/api/claims/" + claim1.id() + "/voucher", Map.of("format", "JSON"), alice.token()),
                409, "VOUCHER_ALREADY_ISSUED", "INVARIANT");

        HttpResult csvRes = postJson("/api/claims/" + mealDeductible.id() + "/voucher", Map.of("format", "CSV"), alice.token());
        assertThat(csvRes.status()).isEqualTo(200);
        VoucherResponse csvVoucher = objectMapper.readValue(csvRes.body(), VoucherResponse.class);
        assertThat(csvVoucher.format()).isEqualTo(VoucherFormat.CSV);
        assertThat(csvVoucher.fileName()).isEqualTo("voucher-" + mealDeductible.id() + ".csv");
        Path csvFile = exportDir.resolve(csvVoucher.fileName());
        byte[] csvBytes = Files.readAllBytes(csvFile);
        assertThat(csvBytes.length).isEqualTo((int) csvVoucher.bytesWritten());
        assertThat(sha256Hex(csvBytes)).isEqualTo(csvVoucher.checksumSha256());
        String csvText = new String(csvBytes, StandardCharsets.UTF_8);
        assertZeroLeak(csvText);
        String[] csvLines = csvText.trim().split("\n");
        assertThat(csvLines).hasSize(2);
        assertThat(csvLines[0]).isEqualTo(
                "id,claimantId,costCenterId,costCenterCode,title,category,"
                        + "amountCents,reimbursableCents,status,approverId,decisionNote,version,voucherIssued");
        assertThat(csvLines[1]).contains("\"Client Working Lunch, Milan\"");
        assertThat(csvLines[1]).contains(",1800,1300,APPROVED,");
        assertThat(csvLines[1]).endsWith(",3,true");

        assertError(postJson("/api/claims/" + mealDeductible.id() + "/voucher", Map.of("format", "CSV"), alice.token()),
                409, "VOUCHER_ALREADY_ISSUED", "INVARIANT");

        // Bob approves daveClaim, then empty JSON {} defaults to JSON voucher
        assertThat(postJson("/api/claims/" + daveClaim.id() + "/decide", Map.of(
                "action", "APPROVE",
                "decisionNote", "Dock approved",
                "expectedVersion", 2
        ), bob.token()).status()).isEqualTo(200);
        HttpResult emptyObjVoucher = send("POST", "/api/claims/" + daveClaim.id() + "/voucher", "{}", dave.token(), "Bearer");
        assertThat(emptyObjVoucher.status()).isEqualTo(200);
        assertThat(objectMapper.readValue(emptyObjVoucher.body(), VoucherResponse.class).format())
                .isEqualTo(VoucherFormat.JSON);

        try (var files = Files.list(exportDir)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList())
                    .noneMatch(name -> name.endsWith(".tmp"));
        }

        // 9. OpenAPI spec endpoint loads cleanly
        HttpResult apiDocs = send("GET", "/v3/api-docs", null, null, "Bearer");
        assertThat(apiDocs.status()).isEqualTo(200);
        assertThat(apiDocs.body()).contains("/api/claims/{id}/voucher");
    }

    @Test
    void voucherWriterReturns503OnIoErrorWithoutTempFiles() throws Exception {
        Path blockingFile = exportDir.resolve("not-a-directory");
        Files.writeString(blockingFile, "locked");
        AppProperties badProps = new AppProperties(
                new AppProperties.Export(blockingFile.toString()),
                new AppProperties.Jwt("rosetta-expenseflow-m7-jwt-secret-2026-min-32-bytes", 3600)
        );
        VoucherWriterService writer = new VoucherWriterService(badProps, objectMapper);
        ExpenseClaimResponse claim = new ExpenseClaimResponse(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "ENG-2026",
                "Ticket", ExpenseCategory.TRAVEL, 5000, 5000, ClaimStatus.APPROVED,
                UUID.randomUUID(), "Approved", 2, true, java.time.Instant.now(), java.time.Instant.now());

        assertThatThrownBy(() -> writer.writeAtomicVoucher(claim, VoucherFormat.JSON))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> {
                    DomainException de = (DomainException) ex;
                    assertThat(de.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(de.getCode()).isEqualTo("VOUCHER_IO_ERROR");
                    assertThat(de.getCategory()).isEqualTo("FS_IO");
                });
    }

    @Test
    void voucherWriterEscapesCsvRfc4180AndNulls() throws Exception {
        AppProperties props = new AppProperties(
                new AppProperties.Export(exportDir.toString()),
                new AppProperties.Jwt("rosetta-expenseflow-m7-jwt-secret-2026-min-32-bytes", 3600)
        );
        VoucherWriterService writer = new VoucherWriterService(props, objectMapper);
        UUID id = UUID.randomUUID();
        ExpenseClaimResponse claim = new ExpenseClaimResponse(
                id, UUID.randomUUID(), UUID.randomUUID(), "ENG-2026",
                "Hotel \"Grand\", Rome", ExpenseCategory.LODGING, 10_000, 10_000,
                ClaimStatus.APPROVED, null, null, 1, true,
                java.time.Instant.now(), java.time.Instant.now());

        VoucherResponse res = writer.writeAtomicVoucher(claim, VoucherFormat.CSV);
        String csv = Files.readString(exportDir.resolve(res.fileName()), StandardCharsets.UTF_8);
        String[] lines = csv.trim().split("\n");
        assertThat(lines).hasSize(2);
        assertThat(lines[1]).contains("\"Hotel \"\"Grand\"\", Rome\"");
        assertThat(lines[1]).contains(",APPROVED,,,1,true");
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private List<HttpResult> runConcurrentPuts(UUID claimId, String token, long expectedVersion, int count)
            throws Exception {
        List<Callable<HttpResult>> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final int idx = i;
            tasks.add(() -> putJson("/api/claims/" + claimId, Map.of(
                    "title", "Hotel Pass #" + idx,
                    "category", "LODGING",
                    "amountCents", 135_000 + idx * 100L,
                    "expectedVersion", expectedVersion
            ), token));
        }
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResult>> futures = pool.invokeAll(tasks);
            List<HttpResult> results = new ArrayList<>(count);
            for (Future<HttpResult> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    private AuthOperatorResponse register(String email, String fullName, String role, String iban, String password)
            throws Exception {
        HttpResult res = postJson("/api/operators", Map.of(
                "email", email,
                "fullName", fullName,
                "role", role,
                "iban", iban,
                "password", password
        ), null);
        assertThat(res.status()).isEqualTo(201);
        assertZeroLeak(res.body());
        return objectMapper.readValue(res.body(), AuthOperatorResponse.class);
    }

    private ExpenseClaimResponse createClaim(
            String token, String ccCode, String title, ExpenseCategory category, long amountCents) throws Exception {
        HttpResult res = postJson("/api/claims", Map.of(
                "costCenterCode", ccCode,
                "title", title,
                "category", category.name(),
                "amountCents", amountCents
        ), token);
        assertThat(res.status()).isEqualTo(201);
        assertZeroLeak(res.body());
        return objectMapper.readValue(res.body(), ExpenseClaimResponse.class);
    }

    private ApiErrorResponse assertError(HttpResult res, int expectedStatus, String code, String category)
            throws Exception {
        assertThat(res.status()).isEqualTo(expectedStatus);
        assertZeroLeak(res.body());
        ApiErrorResponse err = objectMapper.readValue(res.body(), ApiErrorResponse.class);
        assertThat(err.code()).isEqualTo(code);
        assertThat(err.category()).isEqualTo(category);
        assertThat(err.message()).isNotBlank();
        assertThat(err.path()).isNotBlank();
        assertThat(err.timestamp()).isNotNull();
        Map<String, Object> raw = objectMapper.readValue(res.body(), new TypeReference<>() {});
        assertThat(raw).containsKeys("code", "category", "message", "fieldErrors", "timestamp", "path");
        return err;
    }

    private void assertZeroLeak(String payload) {
        assertThat(payload)
                .doesNotContainPattern("\"iban\"\\s*:")
                .doesNotContainPattern("\"passwordHash\"\\s*:")
                .doesNotContainPattern("\"password_hash\"\\s*:")
                .doesNotContainPattern("\"rejectedValue\"\\s*:")
                .doesNotContain(ALICE_IBAN)
                .doesNotContain(BOB_IBAN)
                .doesNotContain(CAROL_IBAN)
                .doesNotContain(DAVE_IBAN)
                .doesNotContain(BAD_IBAN_PROBE)
                .doesNotContain(BAD_PASS_PROBE)
                .doesNotContain("org.springframework.");
    }

    private HttpResult postJson(String path, Object body, String token) throws Exception {
        return send("POST", path, objectMapper.writeValueAsString(body), token, "Bearer");
    }

    private HttpResult putJson(String path, Object body, String token) throws Exception {
        return send("PUT", path, objectMapper.writeValueAsString(body), token, "Bearer");
    }

    private HttpResult send(String method, String path, String body, String token, String scheme) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) {
            builder.header("Authorization", scheme + " " + token);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else if ("POST".equals(method) || "PUT".equals(method)) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new HttpResult(response.statusCode(), response.body());
    }

    private JsonNode json(String raw) throws Exception {
        return objectMapper.readTree(raw);
    }
}
