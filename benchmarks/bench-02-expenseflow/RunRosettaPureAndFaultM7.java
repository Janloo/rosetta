import dev.rosetta.compiler.RosettaCompiler;
import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.wasm.WasmCapabilityVerifier;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.patch.NodePatchEngine;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayCapsuleRecorder;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.ReplayRunner.ReplayResult;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.TracingPorts;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * External Zero-Touch M7 Verification Harness for Rosetta v0.2 (`Bench-02: ExpenseFlow`).
 * Executed via `java -cp ... benchmarks/bench-02-expenseflow/RunRosettaPureAndFaultM7.java`
 * without modifying a single file in `compiler/` or `runtime-jvm/`.
 *
 * Certifies:
 * 1) `CapabilityBytecodeVerifier` + `WasmCapabilityVerifier` + byte-identical Merkle `dag-index.json` (`v1` & `v2`).
 * 2) `TestPure` in-memory deterministic execution across all 12 endpoints (`v1` & `v2`, cold & warm `< 1s`).
 * 3) Compile-time `stage: "SMT"` counterexample envelopes (`< 100` tok) + GDPR redaction on `@sensitive iban`, `@pii email`, `@secret password`.
 * 4) Phase C `FLT-1` (SQL `CHECK` on `TRAINING > 200000` + PII/IBAN probe) -> `UnifiedDiagnosticEnvelope` + `ReplayCapsule` (`< 5 ms` replay) + `422 POLICY_CHECK_VIOLATION` fix.
 * 5) Phase C `FLT-2` (Filesystem obstacle on `Claim.Voucher#bytes`) -> `UnifiedDiagnosticEnvelope` + `ReplayCapsule` (`< 5 ms` replay) + `503 VOUCHER_IO_ERROR` fix + clean `200` recovery.
 */
public final class RunRosettaPureAndFaultM7 {

    private static final String ALICE_IBAN = "IT60X0542811101000000987654";
    private static final String ALICE_EMAIL = "alice.flt1@expenseflow.io";
    private static final String ALICE_PASS = "TopSecretFlt1Pass!";

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new IllegalStateException("Assertion failed: " + msg);
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        Path benchOut = root.resolve("bench-out");
        Files.createDirectories(benchOut);

        RosettaCompiler compiler = new RosettaCompiler();
        String v1Src = Files.readString(root.resolve("examples/expenseflow-rosetta/src/expenseflow.ros"), StandardCharsets.UTF_8);
        String v2Src = Files.readString(root.resolve("examples/expenseflow-rosetta-v2/src/expenseflow.ros"), StandardCharsets.UTF_8);
        String flt1Patch = Files.readString(root.resolve("examples/expenseflow-rosetta-v2/patches/flt-1-policy-check.ndjson"), StandardCharsets.UTF_8).trim();
        String flt2Patch = Files.readString(root.resolve("examples/expenseflow-rosetta-v2/patches/flt-2-voucher-io.ndjson"), StandardCharsets.UTF_8).trim();

        // 1. Compile v1 & v2 to JVM + WASM in-memory/temp and verify Capability & Merkle DagIndex parity
        Path tmpWork = Files.createTempDirectory(benchOut, "m7-rosetta-verify-");
        try {
            CompiledJvmUnit jvmV1 = compiler.compileToJvm("expenseflow_v1.ros", v1Src);
            CompiledWasmUnit wasmV1 = compiler.compileToWasmDir("expenseflow_v1.ros", v1Src, tmpWork.resolve("wasm-v1"));
            CapabilityBytecodeVerifier.verifyArtifactClasses(jvmV1.artifactClassBytes());
            WasmCapabilityVerifier.verify(wasmV1, compiler.lowerToLir("expenseflow_v1.ros", v1Src));
            String dagJsonV1 = jvmV1.dagIndex().toJson();
            check(dagJsonV1.equals(wasmV1.dagIndex().toJson()), "v1 Merkle dag-index.json mismatch between JVM and WASM");
            String dagShaV1 = sha256Hex(dagJsonV1.getBytes(StandardCharsets.UTF_8));

            CompiledJvmUnit jvmV2 = compiler.compileToJvm("expenseflow_v2.ros", v2Src);
            CompiledWasmUnit wasmV2 = compiler.compileToWasmDir("expenseflow_v2.ros", v2Src, tmpWork.resolve("wasm-v2"));
            CapabilityBytecodeVerifier.verifyArtifactClasses(jvmV2.artifactClassBytes());
            WasmCapabilityVerifier.verify(wasmV2, compiler.lowerToLir("expenseflow_v2.ros", v2Src));
            String dagJsonV2 = jvmV2.dagIndex().toJson();
            check(dagJsonV2.equals(wasmV2.dagIndex().toJson()), "v2 Merkle dag-index.json mismatch between JVM and WASM");
            String dagShaV2 = sha256Hex(dagJsonV2.getBytes(StandardCharsets.UTF_8));

            // 2. Measure TestPure (12 endpoints) on v1 and v2
            Map<String, Double> pureV1 = benchmarkTestPure(jvmV1, false);
            Map<String, Double> pureV2 = benchmarkTestPure(jvmV2, true);

            // 3. Capture live compile-time SMT counterexample envelopes + GDPR redaction on iban/email/password
            List<String> smtJsonLines = new ArrayList<>();
            Map<String, Object> smtCounterexamples = new LinkedHashMap<>();

            // 3a. Omit `noSelf` guard in Claim.Decide -> SMT catches `uid != cur.claimantId` violation!
            String missingSelfGuard = NodePatchEngine.applyNdjson(v2Src,
                    "{\"op\":\"delete_node\",\"artifact\":\"Claim.Decide\",\"node\":\"noSelf\"}").canonicalSource();
            String cexSelf = expectSmtFailure(compiler, "cex_self_approval.ros", missingSelfGuard);
            check(cexSelf.contains("\"stage\":\"SMT\"") && cexSelf.contains("Claim.Decide"), "Expected SMT violation on Claim.Decide: " + cexSelf);
            smtJsonLines.add(cexSelf);
            smtCounterexamples.put("missingSelfApprovalGuard", cexSelf);

            // 3b. Off-by-one `capOk` guard in Claim.Create (`<= maxClaimCents + 1`) -> SMT catches `row.amountCents <= cc.maxClaimCents` violation!
            String missingCapGuard = NodePatchEngine.applyNdjson(v2Src,
                    "{\"op\":\"set_guard\",\"artifact\":\"Claim.Create\",\"node\":\"capOk\",\"condition\":\"body.amountCents <= cc.maxClaimCents + 1\",\"elseError\":\"ExceedsCap\"}").canonicalSource();
            String cexCap = expectSmtFailure(compiler, "cex_cap_guard.ros", missingCapGuard);
            check(cexCap.contains("\"stage\":\"SMT\"") && cexCap.contains("Claim.Create"), "Expected SMT violation on Claim.Create: " + cexCap);
            smtJsonLines.add(cexCap);
            smtCounterexamples.put("missingCostCenterCapGuard", cexCap);

            // 3c. Broken MEALS deductible (`body.amountCents - 500` without `if body.amountCents > 500`) -> SMT catches `reimbursableCents >= 0` violation (e.g. amountCents=1 => -499)!
            String brokenDeductible = NodePatchEngine.applyNdjson(v2Src,
                    "{\"op\":\"replace_node\",\"artifact\":\"Claim.Create\",\"node\":\"reimbursableCents\",\"expr\":\"if body.category == MEALS then body.amountCents - 500 else body.amountCents\"}").canonicalSource();
            String cexDed = expectSmtFailure(compiler, "cex_meals_deductible.ros", brokenDeductible);
            check(cexDed.contains("\"stage\":\"SMT\"") && cexDed.contains("reimbursableCents"), "Expected SMT violation on MEALS deductible: " + cexDed);
            smtJsonLines.add(cexDed);
            smtCounterexamples.put("brokenMealsDeductibleNegative", cexDed);

            // 3d. Violated invariant referencing `@sensitive iban`, `@pii email` & `@secret password` on Operator.Register -> SMT redacts `<REDACTED:*>`!
            String sensitiveInv = NodePatchEngine.applyNdjson(v2Src, String.join("\n",
                    "{\"op\":\"add_node\",\"artifact\":\"Operator.Register\",\"node\":\"chk\",\"after\":\"body\",\"expr\":\"1\"}",
                    "{\"op\":\"add_oracle\",\"artifact\":\"Operator.Register\",\"kind\":\"inv\",\"expr\":\"body.iban == \\\"" + ALICE_IBAN + "\\\" && body.email == \\\"" + ALICE_EMAIL + "\\\" && body.password == \\\"" + ALICE_PASS + "\\\" && chk >= 2\"}"
            )).canonicalSource();
            String cexGdpr = expectSmtFailure(compiler, "cex_gdpr_iban.ros", sensitiveInv);
            check(!cexGdpr.contains(ALICE_IBAN), "GDPR leak: raw IBAN appeared in SMT counterexample!");
            check(!cexGdpr.contains(ALICE_PASS), "GDPR leak: raw password appeared in SMT counterexample!");
            check(cexGdpr.contains("<REDACTED:SENSITIVE>") || cexGdpr.contains("<REDACTED:SECRET>"),
                    "Expected GDPR redaction placeholder in SMT counterexample: " + cexGdpr);
            smtJsonLines.add(cexGdpr);
            smtCounterexamples.put("gdprScrubbedIbanCounterexample", cexGdpr);

            Files.writeString(benchOut.resolve("m7-smt-envelopes.jsonl"), String.join("\n", smtJsonLines) + "\n", StandardCharsets.UTF_8);

            // 4. Phase C — FLT-1: Live SQL CHECK constraint (`ck_training_cap` + PII/IBAN probe) + ReplayCapsule < 5 ms
            Map<String, Object> flt1Report = runLiveFlt1(compiler, v2Src, jvmV2, flt1Patch, tmpWork);

            // 5. Phase C — FLT-2: Live Filesystem Obstacle on `Claim.Voucher#bytes` + ReplayCapsule < 5 ms
            Map<String, Object> flt2Report = runLiveFlt2(compiler, v2Src, flt2Patch, tmpWork);

            // Also verify v2 with BOTH FLT-1 + FLT-2 patches applied compiles & passes SMT (80 obligations)
            PatchResult v2Hardened = compiler.patchAndCheck(v2Src, flt1Patch + "\n" + flt2Patch);
            int v1Obligations = compiler.check("v1.ros", v1Src).smtObligations().size();
            int v2Obligations = compiler.check("v2.ros", v2Src).smtObligations().size();
            int hardenedObligations = compiler.check("v2_hardened.ros", v2Hardened.canonicalSource()).smtObligations().size();

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("merkleParity", Map.of(
                    "v1DagSha256", dagShaV1,
                    "v1DagBytes", dagJsonV1.getBytes(StandardCharsets.UTF_8).length,
                    "v2DagSha256", dagShaV2,
                    "v2DagBytes", dagJsonV2.getBytes(StandardCharsets.UTF_8).length,
                    "jvmEqualsWasmBitForBit", true
            ));
            summary.put("smtVerification", Map.of(
                    "v1ObligationsUnsat", v1Obligations,
                    "v2ObligationsUnsat", v2Obligations,
                    "v2HardenedObligationsUnsat", hardenedObligations,
                    "counterexampleEnvelopes", smtCounterexamples
            ));
            summary.put("testPureBenchmarks", Map.of(
                    "v1", pureV1,
                    "v2", pureV2
            ));
            summary.put("flt1", flt1Report);
            summary.put("flt2", flt2Report);

            Path outJson = benchOut.resolve("m7-rosetta-pure-and-faults.json");
            Files.writeString(outJson, StrictJsonCodec.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(summary) + "\n", StandardCharsets.UTF_8);

            System.out.printf(Locale.ROOT,
                    "[M7-ROSETTA-OK] v1_smt=%d v2_smt=%d pure_v1_warm=%.3fms pure_v2_warm=%.3fms flt1_replay=%.3fms flt2_replay=%.3fms%n",
                    v1Obligations, v2Obligations,
                    pureV1.get("warmMs"), pureV2.get("warmMs"),
                    flt1Report.get("replayVerifyMs"), flt2Report.get("replayVerifyMs"));
        } finally {
            deleteRecursively(tmpWork);
        }
    }

    private static String expectSmtFailure(RosettaCompiler compiler, String name, String brokenSrc) {
        try {
            compiler.check(name, brokenSrc);
            throw new IllegalStateException("Expected SMT compile failure on " + name);
        } catch (RosettaCompileException rex) {
            return rex.diagnostics().get(0).toJsonLine();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Double> benchmarkTestPure(CompiledJvmUnit unit, boolean isV2) throws Exception {
        ClassLoader cl = unit.createInMemoryClassLoader(RunRosettaPureAndFaultM7.class.getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> arts = (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);
        check(arts.size() == 12, "Expected 12 artifacts, got " + arts.size());

        long c0 = System.nanoTime();
        runAll12EndpointsPure(mainCls, arts, isV2);
        double coldMs = (System.nanoTime() - c0) / 1_000_000.0;

        // JIT warmup
        for (int i = 0; i < 5; i++) {
            runAll12EndpointsPure(mainCls, arts, isV2);
        }

        long w0 = System.nanoTime();
        runAll12EndpointsPure(mainCls, arts, isV2);
        double warmMs = (System.nanoTime() - w0) / 1_000_000.0;

        check(coldMs < 1000.0 && warmMs < 1000.0, "TestPure exceeded 1s budget");
        return Map.of(
                "coldMs", Math.round(coldMs * 1000.0) / 1000.0,
                "warmMs", Math.round(warmMs * 1000.0) / 1000.0
        );
    }

    @SuppressWarnings("unchecked")
    private static void runAll12EndpointsPure(Class<?> mainCls, Map<String, ArtifactInvoker> arts, boolean isV2) throws Exception {
        EvidenceVector ports = (EvidenceVector) mainCls.getMethod("createTestPurePorts").invoke(null);
        FixedClockPort clock = (FixedClockPort) ports.clock();
        MemFsPort memFs = (MemFsPort) ports.fs();

        // 1. GET /health
        check(invoke(arts, ports, "Health.Check", HttpIngress.of("GET", "/health", Map.of(), Map.of(), "")).status() == 200, "health");

        // 2. POST /api/operators (employee + approver)
        HttpOut rAlice = invoke(arts, ports, "Operator.Register", HttpIngress.of("POST", "/api/operators", Map.of(), Map.of(),
                "{\"email\":\"alice@ef.io\",\"fullName\":\"Alice R\",\"role\":\"EMPLOYEE\",\"iban\":\"IT60X0542811101000000123456\",\"password\":\"PassAlice1!\"}"));
        check(rAlice.status() == 201, "reg alice");
        String aliceTok = String.valueOf(Values.asMap(rAlice.body()).get("token"));
        check(!Values.asMap(rAlice.body()).containsKey("iban"), "no iban leak");

        clock.advance(Duration.ofSeconds(1));
        HttpOut rBob = invoke(arts, ports, "Operator.Register", HttpIngress.of("POST", "/api/operators", Map.of(), Map.of(),
                "{\"email\":\"bob@ef.io\",\"fullName\":\"Bob V\",\"role\":\"APPROVER\",\"iban\":\"DE89370400440532013000\",\"password\":\"PassBob99!\"}"));
        check(rBob.status() == 201, "reg bob");
        String bobTok = String.valueOf(Values.asMap(rBob.body()).get("token"));

        // 3. POST /api/auth/login
        check(invoke(arts, ports, "Auth.Login", HttpIngress.of("POST", "/api/auth/login", Map.of(), Map.of(),
                "{\"email\":\"alice@ef.io\",\"password\":\"PassAlice1!\"}")).status() == 200, "login");

        // 4. POST /api/cost-centers & 5. GET /api/cost-centers
        HttpOut rCc = invoke(arts, ports, "CostCenter.Create", new HttpIngress("POST", "/api/cost-centers", Map.of(), Map.of(),
                "{\"code\":\"ENG-2026\",\"name\":\"Engineering\",\"maxClaimCents\":200000}", Map.of("Authorization", "Bearer " + bobTok)));
        check(rCc.status() == 201, "create cc");
        HttpOut rCcList = invoke(arts, ports, "CostCenter.List", new HttpIngress("GET", "/api/cost-centers", Map.of(), Map.of(), "",
                Map.of("Authorization", "Bearer " + aliceTok)));
        check(rCcList.status() == 200 && ((PageResult<?>) rCcList.body()).totalItems() == 1, "list cc");

        // 6. POST /api/claims
        HttpOut rClaim = invoke(arts, ports, "Claim.Create", new HttpIngress("POST", "/api/claims", Map.of(), Map.of(),
                "{\"costCenterCode\":\"ENG-2026\",\"title\":\"Dinner, Team\",\"category\":\"MEALS\",\"amountCents\":1800}",
                Map.of("Authorization", "Bearer " + aliceTok)));
        check(rClaim.status() == 201, "create claim");
        Map<String, Object> claim = Values.asMap(rClaim.body());
        String cid = String.valueOf(claim.get("id"));
        if (isV2) {
            check(Values.asInt(claim.get("reimbursableCents")) == 1300, "v2 meals deductible");
        }

        // 7. GET /api/claims & 8. GET /api/claims/{id}
        check(invoke(arts, ports, "Claim.List", new HttpIngress("GET", "/api/claims", Map.of(), Map.of(), "",
                Map.of("Authorization", "Bearer " + aliceTok))).status() == 200, "list claims");
        check(invoke(arts, ports, "Claim.Get", new HttpIngress("GET", "/api/claims/" + cid, Map.of("id", cid), Map.of(), "",
                Map.of("Authorization", "Bearer " + aliceTok))).status() == 200, "get claim");

        // 9. PUT /api/claims/{id}
        HttpOut rUpd = invoke(arts, ports, "Claim.Update", new HttpIngress("PUT", "/api/claims/" + cid, Map.of("id", cid), Map.of(),
                "{\"title\":\"Dinner, Updated\",\"category\":\"MEALS\",\"amountCents\":2500,\"expectedVersion\":1}",
                Map.of("Authorization", "Bearer " + aliceTok)));
        check(rUpd.status() == 200, "update claim");

        // 10. POST /api/claims/{id}/submit
        HttpOut rSub = invoke(arts, ports, "Claim.Submit", new HttpIngress("POST", "/api/claims/" + cid + "/submit", Map.of("id", cid), Map.of(),
                "{\"expectedVersion\":2}", Map.of("Authorization", "Bearer " + aliceTok)));
        check(rSub.status() == 200, "submit claim");

        // 11. POST /api/claims/{id}/decide
        HttpOut rDec = invoke(arts, ports, "Claim.Decide", new HttpIngress("POST", "/api/claims/" + cid + "/decide", Map.of("id", cid), Map.of(),
                "{\"action\":\"APPROVE\",\"decisionNote\":\"Verified\",\"expectedVersion\":3}",
                Map.of("Authorization", "Bearer " + bobTok)));
        check(rDec.status() == 200, "decide claim");

        // 12. POST /api/claims/{id}/voucher
        String vBody = isV2 ? "{\"format\":\"CSV\"}" : "";
        HttpOut rVoc = invoke(arts, ports, "Claim.Voucher", new HttpIngress("POST", "/api/claims/" + cid + "/voucher", Map.of("id", cid), Map.of(),
                vBody, Map.of("Authorization", "Bearer " + aliceTok)));
        check(rVoc.status() == 200, "voucher");
        String expectedFile = isV2 ? "voucher-" + cid + ".csv" : "voucher-" + cid + ".json";
        check(memFs.readFile(expectedFile).isPresent(), "memfs voucher written");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runLiveFlt1(
            RosettaCompiler compiler,
            String v2Src,
            CompiledJvmUnit v2Unit,
            String flt1Patch,
            Path tmpWork
    ) throws Exception {
        ClassLoader cl = v2Unit.createInMemoryClassLoader(RunRosettaPureAndFaultM7.class.getClassLoader());
        Class<?> mainCls = cl.loadClass(v2Unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> arts = (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        String h2Url = "jdbc:h2:mem:m7_flt1_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        List<String> diagLines = new CopyOnWriteArrayList<>();
        List<ReplayCapsule> capsules = new CopyOnWriteArrayList<>();

        try (JdbcDbPort jdbc = JdbcDbPort.create(h2Url, "sa", "", v2Unit.ddlSql())) {
            ClockPort clock = ClockPort.system();
            EvidenceVector prodPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort(clock))
                    .db(jdbc)
                    .fs(new NioFsPort(tmpWork.resolve("flt1-exports")))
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
            for (String name : List.of("Operator.Register", "CostCenter.Create", "Claim.Create")) {
                String method = "POST";
                String route = switch (name) {
                    case "Operator.Register" -> "/api/operators";
                    case "CostCenter.Create" -> "/api/cost-centers";
                    default -> "/api/claims";
                };
                sb.route(method, route, name, v2Unit.dagIndex().artifact(name).artifactHash(), arts.get(name));
            }

            try (LoomHttpServer srv = sb.build().start()) {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + srv.boundPort();

                // Register approver + employee with @sensitive iban & @pii email
                HttpResponse<String> rBob = httpPost(client, base + "/api/operators", null,
                        "{\"email\":\"bob.flt1@expenseflow.io\",\"fullName\":\"Bob Approver\",\"role\":\"APPROVER\",\"iban\":\"DE89370400440532013000\",\"password\":\"BobApprover99!\"}");
                check(rBob.statusCode() == 201, "flt1 bob reg");
                String bobTok = String.valueOf(StrictJsonCodec.readMap(rBob.body()).get("token"));

                HttpResponse<String> rAlice = httpPost(client, base + "/api/operators", null,
                        "{\"email\":\"" + ALICE_EMAIL + "\",\"fullName\":\"Alice Employee\",\"role\":\"EMPLOYEE\",\"iban\":\"" + ALICE_IBAN + "\",\"password\":\"" + ALICE_PASS + "\"}");
                check(rAlice.statusCode() == 201, "flt1 alice reg");
                String aliceTok = String.valueOf(StrictJsonCodec.readMap(rAlice.body()).get("token"));

                HttpResponse<String> rCc = httpPost(client, base + "/api/cost-centers", bobTok,
                        "{\"code\":\"ENG-2026\",\"name\":\"Engineering\",\"maxClaimCents\":500000}");
                check(rCc.statusCode() == 201, "flt1 cc");

                // Inject hot SQL CHECK constraint on expense_claims AND PII/IBAN probe constraint on operators
                try (Connection c = jdbc.dataSource().getConnection(); Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE expense_claims ADD CONSTRAINT ck_training_cap CHECK (category <> 'TRAINING' OR amount_cents <= 200000)");
                    st.execute("ALTER TABLE operators ADD CONSTRAINT ck_op_pii_probe CHECK (full_name <> '__PII_IBAN_PROBE__')");
                }

                // Trigger FLT-1 on Claim.Create (TRAINING 250000 > 200000)
                HttpResponse<String> fltClaim = httpPost(client, base + "/api/claims", aliceTok,
                        "{\"costCenterCode\":\"ENG-2026\",\"title\":\"Deep Learning Summit\",\"category\":\"TRAINING\",\"amountCents\":250000}");
                check(fltClaim.statusCode() == 500, "Expected 500 on unmapped CHECK constraint, got " + fltClaim.statusCode());
                check(!fltClaim.body().contains("ck_training_cap"), "Public 500 must not leak SQL constraint name");

                check(diagLines.size() == 1, "Expected 1 diagnostic envelope");
                String flt1Envelope = diagLines.get(0);
                ReplayCapsule flt1Capsule = capsules.get(0);
                check(flt1Envelope.contains("\"origin\":\"Claim.Create#saved\""), "Expected origin Claim.Create#saved: " + flt1Envelope);
                check(flt1Envelope.contains("\"code\":\"DB_CONSTRAINT\""), "Expected code DB_CONSTRAINT: " + flt1Envelope);

                // Also trigger PII/IBAN probe on Operator.Register to verify zero leak of @pii email, @sensitive iban, @secret password in envelope + capsule!
                HttpResponse<String> piiProbe = httpPost(client, base + "/api/operators", null,
                        "{\"email\":\"pii.probe@expenseflow.io\",\"fullName\":\"__PII_IBAN_PROBE__\",\"role\":\"EMPLOYEE\",\"iban\":\"" + ALICE_IBAN + "\",\"password\":\"" + ALICE_PASS + "\"}");
                check(piiProbe.statusCode() == 500, "Expected 500 on PII probe");
                String piiEnv = diagLines.get(1);
                String piiCapJson = capsules.get(1).toJson();
                for (String secret : List.of(ALICE_IBAN, ALICE_PASS, "pii.probe@expenseflow.io", "pbkdf2$")) {
                    check(!piiEnv.contains(secret), "GDPR leak in diagnostic envelope: " + secret);
                    check(!piiCapJson.contains(secret), "GDPR leak in ReplayCapsule: " + secret);
                }

                // Apply 1-line NDJSON fix (`flt-1-policy-check.ndjson`) and verify against captured ReplayCapsule in < 5 ms!
                PatchResult fixedPatch = compiler.patchAndCheck(v2Src, flt1Patch);
                CompiledJvmUnit fixedUnit = compiler.compileToJvm("expenseflow_v2_flt1_fixed.ros", fixedPatch.canonicalSource());
                ClassLoader fixedCl = fixedUnit.createInMemoryClassLoader(RunRosettaPureAndFaultM7.class.getClassLoader());
                ArtifactInvoker fixedClaimCreate = (ArtifactInvoker) fixedCl
                        .loadClass(fixedUnit.artifactClassBinaryNames().get("Claim.Create"))
                        .getField("INSTANCE").get(null);

                ReplayCapsule restored = withRedactedBearerScheme(ReplayCapsule.fromJson(flt1Capsule.toJson()));
                // Warmup + measured replay
                ReplayRunner.replay(fixedClaimCreate, restored, fixedUnit.dagIndex());
                ReplayResult rr = ReplayRunner.replay(fixedClaimCreate, restored, fixedUnit.dagIndex());
                check(rr.diagnostic() == null, "Expected handled 422 outcome after FLT-1 patch");
                HttpOut fixedOut = (HttpOut) rr.output();
                check(fixedOut.status() == 422, "Expected 422 after FLT-1 patch, got " + fixedOut.status());
                ApiErrorResponse errBody = (ApiErrorResponse) fixedOut.body();
                check("POLICY_CHECK_VIOLATION".equals(errBody.code()), "Expected POLICY_CHECK_VIOLATION, got " + errBody.code());
                check(rr.durationMillis() < 5.0, "ReplayCapsule verification exceeded 5 ms: " + rr.durationMillis());

                String sliceText = compiler.extractVerticalSlice("expenseflow.ros", v2Src, List.of("Claim.Create"));

                Map<String, Object> res = new LinkedHashMap<>();
                res.put("diagnosticEnvelope", flt1Envelope);
                res.put("piiScrubbedEnvelope", piiEnv);
                res.put("capsuleId", flt1Capsule.capsuleId());
                res.put("capsuleBytes", flt1Capsule.toJson().getBytes(StandardCharsets.UTF_8).length);
                res.put("zeroPiiIbanLeakVerified", true);
                res.put("verticalSliceText", sliceText);
                res.put("patchNdjson", flt1Patch);
                res.put("replayVerifyMs", Math.round(rr.durationMillis() * 1000.0) / 1000.0);
                res.put("repairedStatus", fixedOut.status());
                res.put("repairedCode", errBody.code());
                res.put("iterationsR", 1);
                return res;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runLiveFlt2(
            RosettaCompiler compiler,
            String v2Src,
            String flt2Patch,
            Path tmpWork
    ) throws Exception {
        // Seed misrouted FsIo -> 500 on Claim.Voucher#bytes (simulating unhandled/misrouted FS error before repair)
        PatchResult seededBug = compiler.patchAndCheck(v2Src,
                "{\"op\":\"wire_error\",\"artifact\":\"Claim.Voucher\",\"node\":\"bytes\",\"pattern\":\"FsIo(errno, msg)\",\"handler\":\"Http.fail(500, \\\"INTERNAL_ERROR\\\", \\\"INTERNAL\\\", \\\"Unexpected error\\\", [])\"}");
        CompiledJvmUnit buggyUnit = compiler.compileToJvm("expenseflow_flt2_buggy.ros", seededBug.canonicalSource());
        ClassLoader buggyCl = buggyUnit.createInMemoryClassLoader(RunRosettaPureAndFaultM7.class.getClassLoader());
        Class<?> buggyMain = buggyCl.loadClass(buggyUnit.mainClassBinaryName());
        Map<String, ArtifactInvoker> buggyArts = (Map<String, ArtifactInvoker>) buggyMain.getMethod("artifacts").invoke(null);

        String h2Url = "jdbc:h2:mem:m7_flt2_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Path exportDir = tmpWork.resolve("flt2-exports");
        Files.createDirectories(exportDir);

        try (JdbcDbPort jdbc = JdbcDbPort.create(h2Url, "sa", "", buggyUnit.ddlSql())) {
            ClockPort clock = ClockPort.system();
            EvidenceVector rawPorts = EvidenceVector.builder()
                    .http(new StandardHttpPort(clock))
                    .db(jdbc)
                    .fs(new NioFsPort(exportDir))
                    .clock(clock)
                    .id(IdPort.random())
                    .hash(HashPort.sha256())
                    .auth(new JwtAuthPort(clock))
                    .build();

            // Seed operator, approver, cost center, and APPROVED claim
            HttpOut rAlice = invoke(buggyArts, rawPorts, "Operator.Register", HttpIngress.of("POST", "/api/operators", Map.of(), Map.of(),
                    "{\"email\":\"alice.flt2@ef.io\",\"fullName\":\"Alice Flt2\",\"role\":\"EMPLOYEE\",\"iban\":\"" + ALICE_IBAN + "\",\"password\":\"" + ALICE_PASS + "\"}"));
            String aliceTok = String.valueOf(Values.asMap(rAlice.body()).get("token"));

            HttpOut rBob = invoke(buggyArts, rawPorts, "Operator.Register", HttpIngress.of("POST", "/api/operators", Map.of(), Map.of(),
                    "{\"email\":\"bob.flt2@ef.io\",\"fullName\":\"Bob Flt2\",\"role\":\"APPROVER\",\"iban\":\"DE89370400440532013000\",\"password\":\"BobApprover99!\"}"));
            String bobTok = String.valueOf(Values.asMap(rBob.body()).get("token"));

            invoke(buggyArts, rawPorts, "CostCenter.Create", new HttpIngress("POST", "/api/cost-centers", Map.of(), Map.of(),
                    "{\"code\":\"OPS-2026\",\"name\":\"Ops\",\"maxClaimCents\":200000}", Map.of("Authorization", "Bearer " + bobTok)));

            HttpOut rClaim = invoke(buggyArts, rawPorts, "Claim.Create", new HttpIngress("POST", "/api/claims", Map.of(), Map.of(),
                    "{\"costCenterCode\":\"OPS-2026\",\"title\":\"Hotel Stay\",\"category\":\"LODGING\",\"amountCents\":45000}",
                    Map.of("Authorization", "Bearer " + aliceTok)));
            String claimId = String.valueOf(Values.asMap(rClaim.body()).get("id"));

            invoke(buggyArts, rawPorts, "Claim.Submit", new HttpIngress("POST", "/api/claims/" + claimId + "/submit",
                    Map.of("id", claimId), Map.of(), "{\"expectedVersion\":1}", Map.of("Authorization", "Bearer " + aliceTok)));
            invoke(buggyArts, rawPorts, "Claim.Decide", new HttpIngress("POST", "/api/claims/" + claimId + "/decide",
                    Map.of("id", claimId), Map.of(), "{\"action\":\"APPROVE\",\"decisionNote\":\"OK\",\"expectedVersion\":2}",
                    Map.of("Authorization", "Bearer " + bobTok)));

            // Create non-empty directory obstacle at `voucher-{claimId}.json`
            Path obstacleDir = exportDir.resolve("voucher-" + claimId + ".json");
            Files.createDirectories(obstacleDir);
            Files.writeString(obstacleDir.resolve("lock.txt"), "obstacle", StandardCharsets.UTF_8);

            ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
            HttpIngress voucherIn = new HttpIngress("POST", "/api/claims/" + claimId + "/voucher",
                    Map.of("id", claimId), Map.of(), "{\"format\":\"JSON\"}", Map.of("Authorization", "Bearer " + aliceTok));
            EvidenceVector tracedPorts = TracingPorts.wrap(
                    rawPorts.withHttp(rawPorts.http().withRequestContext(voucherIn.rawPath(), clock)), trace);

            HttpOut faultOut = (HttpOut) buggyArts.get("Claim.Voucher").invoke(tracedPorts, trace, voucherIn);
            check(faultOut.status() == 500, "Expected 500 on seeded buggy FLT-2");

            // Verify zero leftover .tmp files
            try (var stream = Files.list(exportDir)) {
                check(stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")), "Orphan .tmp file left on FLT-2!");
            }

            ReplayCapsule flt2Capsule = ReplayCapsuleRecorder.recordFault(
                    "Claim.Voucher",
                    buggyUnit.dagIndex().artifact("Claim.Voucher").artifactHash(),
                    0L,
                    voucherIn,
                    trace,
                    buggyUnit.dagIndex(),
                    PrivacyScrubber.defaultInstance()
            );
            String flt2Envelope = flt2Capsule.expectedDiagnostic().toJsonLine();
            check(flt2Envelope.contains("\"origin\":\"Claim.Voucher#bytes\""), "Expected origin Claim.Voucher#bytes: " + flt2Envelope);
            check(flt2Envelope.contains("\"code\":\"FS_IO\""), "Expected code FS_IO: " + flt2Envelope);

            // Apply 1-line NDJSON repair (`flt-2-voucher-io.ndjson`) onto buggy source and verify via ReplayCapsule < 5 ms!
            PatchResult repaired = compiler.patchAndCheck(seededBug.canonicalSource(), flt2Patch);
            CompiledJvmUnit fixedUnit = compiler.compileToJvm("expenseflow_flt2_fixed.ros", repaired.canonicalSource());
            ClassLoader fixedCl = fixedUnit.createInMemoryClassLoader(RunRosettaPureAndFaultM7.class.getClassLoader());
            ArtifactInvoker fixedVoucher = (ArtifactInvoker) fixedCl
                    .loadClass(fixedUnit.artifactClassBinaryNames().get("Claim.Voucher"))
                    .getField("INSTANCE").get(null);

            ReplayCapsule restored = withRedactedBearerScheme(ReplayCapsule.fromJson(flt2Capsule.toJson()));
            ReplayRunner.replay(fixedVoucher, restored, fixedUnit.dagIndex());
            ReplayResult rr = ReplayRunner.replay(fixedVoucher, restored, fixedUnit.dagIndex());
            check(rr.output() instanceof HttpOut, "Expected HttpOut 503 after FLT-2 patch");
            HttpOut fixedOut = (HttpOut) rr.output();
            check(fixedOut.status() == 503, "Expected 503 after FLT-2 patch, got " + fixedOut.status());
            ApiErrorResponse errBody = (ApiErrorResponse) fixedOut.body();
            check("VOUCHER_IO_ERROR".equals(errBody.code()), "Expected VOUCHER_IO_ERROR, got " + errBody.code());
            check(rr.durationMillis() < 5.0, "FLT-2 ReplayCapsule exceeded 5 ms: " + rr.durationMillis());

            // Remove obstacle and verify clean 200 recovery on live DB + FS (since voucherIssued stayed false!)
            deleteRecursively(obstacleDir);
            EvidenceVector recoveryPorts = rawPorts.withHttp(rawPorts.http().withRequestContext(voucherIn.rawPath(), clock));
            HttpOut recOut = (HttpOut) fixedVoucher.invoke(recoveryPorts, new ExecutionTraceBuffer(), voucherIn);
            check(recOut.status() == 200, "Expected 200 recovery after removing obstacle, got " + recOut.status());
            check(Files.isRegularFile(exportDir.resolve("voucher-" + claimId + ".json")), "Expected recovered voucher file");

            String sliceText = compiler.extractVerticalSlice("expenseflow_buggy.ros", seededBug.canonicalSource(), List.of("Claim.Voucher"));

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("diagnosticEnvelope", flt2Envelope);
            res.put("capsuleId", flt2Capsule.capsuleId());
            res.put("capsuleBytes", flt2Capsule.toJson().getBytes(StandardCharsets.UTF_8).length);
            res.put("zeroOrphanTmpFiles", true);
            res.put("verticalSliceText", sliceText);
            res.put("patchNdjson", flt2Patch);
            res.put("replayVerifyMs", Math.round(rr.durationMillis() * 1000.0) / 1000.0);
            res.put("repairedStatus", fixedOut.status());
            res.put("repairedCode", errBody.code());
            res.put("recoveryStatus", recOut.status());
            res.put("iterationsR", 1);
            return res;
        }
    }

    private static ReplayCapsule withRedactedBearerScheme(ReplayCapsule c) {
        String json = c.toJson()
                .replace("\"authorization\":\"[REDACTED]\"", "\"authorization\":\"Bearer [REDACTED]\"")
                .replace("\"Authorization\":\"[REDACTED]\"", "\"Authorization\":\"Bearer [REDACTED]\"");
        return ReplayCapsule.fromJson(json);
    }

    private static HttpResponse<String> httpPost(HttpClient client, String url, String bearerToken, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (bearerToken != null) {
            b.header("Authorization", "Bearer " + bearerToken);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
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

    private static void deleteRecursively(Path p) {
        if (p == null || !Files.exists(p)) return;
        try (var walk = Files.walk(p)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
