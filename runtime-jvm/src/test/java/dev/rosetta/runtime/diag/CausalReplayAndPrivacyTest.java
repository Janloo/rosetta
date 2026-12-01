package dev.rosetta.runtime.diag;

import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.FieldDescriptor;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.SchemaDescriptor;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.ExtPortAdapter;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.TracingPorts;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.HttpReq;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.MemFsPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CausalReplayAndPrivacyTest {

    @Test
    void backwardDataflowSlicerExcludesNonCausalAndDeadBranchesAndScrubsSensitiveFields() {
        Map<String, Sensitivity> schemaSens = Map.of(
                "apiKey", Sensitivity.SECRET,
                "patientName", Sensitivity.PII,
                "icd9Diagnosis", Sensitivity.SENSITIVE
        );

        DagIndex.ArtifactDagInfo artifactDag = new DagIndex.ArtifactDagInfo(
                "Clinical.Admit",
                "h:admit1",
                List.of(
                        new DagIndex.NodeDagInfo("n1_in", 0, List.of(), Map.of()),
                        new DagIndex.NodeDagInfo("n2_unrelated_metric", 1, List.of(), Map.of()),
                        new DagIndex.NodeDagInfo("n3_norm", 2, List.of("n1_in"), Map.of()),
                        new DagIndex.NodeDagInfo("n4_dead_branch", 3, List.of("n3_norm"), Map.of()),
                        new DagIndex.NodeDagInfo("n5_db_insert", 4, List.of("n3_norm"), Map.of())
                ),
                schemaSens
        );
        DagIndex dagIndex = DagIndex.fromJson(new DagIndex("0.1", Map.of("Clinical.Admit", artifactDag)).toJson());

        ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
        trace.recordNode("n1_in", 0, Map.of(
                "code", "ADM-42",
                "apiKey", "sk-live-super-secret-999",
                "patientName", "Mario Rossi",
                "icd9Diagnosis", "410.91"
        ));
        trace.recordNode("n2_unrelated_metric", 1, Map.of("unrelated", "must-not-appear"));
        trace.recordNode("n3_norm", 2, Map.of("code", "ADM-42", "patientName", "Mario Rossi"));
        // Note: n4_dead_branch is never executed; n5_db_insert fails

        PrivacyScrubber scrubber = new PrivacyScrubber("unit-test-hmac-key");
        Map<String, Object> slice = BackwardDataflowSlicer.slice(
                "Clinical.Admit", "n5_db_insert", dagIndex, trace, scrubber);

        // Exact causal ancestors in topological order: [n1_in, n3_norm]
        assertEquals(List.of("n1_in", "n3_norm"), new ArrayList<>(slice.keySet()));
        assertFalse(slice.containsKey("n2_unrelated_metric"));
        assertFalse(slice.containsKey("n4_dead_branch"));

        String sliceJson = StrictJsonCodec.writeString(slice);
        assertFalse(sliceJson.contains("sk-live-super-secret-999"), "Plaintext @secret leaked!");
        assertFalse(sliceJson.contains("Mario Rossi"), "Plaintext @pii leaked!");
        assertFalse(sliceJson.contains("410.91"), "Plaintext @sensitive leaked!");
        assertTrue(sliceJson.contains("[REDACTED]"));
        assertTrue(sliceJson.contains("|len:11")); // "Mario Rossi".length() == 11
        assertTrue(sliceJson.contains("ADM-42"));
    }

    @Test
    void extPortAdapterTrapsNullAndForeignExceptionsWithoutStackTraceLeak() {
        ExtPortAdapter pdfAdapter = ExtPortAdapter.builder("maven:org.example:pdf:1.0.0")
                .op("findMeta", args -> null)
                .op("render", args -> "PDF:" + args.get(0))
                .op("crash", args -> {
                    throw new IllegalArgumentException("Corrupt font table\n\tat org.example.Internal.parse(Internal.java:99)");
                })
                .build();

        Outcome<Opt<Object>> nullOut = pdfAdapter.call("findMeta", List.of());
        assertTrue(nullOut.isOk());
        assertTrue(nullOut.unwrap().isNone(), "Foreign null must become Opt.None");

        Outcome<Opt<Object>> okOut = pdfAdapter.call("render", List.of("doc-1"));
        assertTrue(okOut.isOk());
        assertEquals("PDF:doc-1", okOut.unwrap().unwrap());

        Outcome<Opt<Object>> errOut = pdfAdapter.call("crash", List.of());
        assertTrue(errOut.isErr());
        assertEquals("ExtErr", errOut.unwrapErr().variant());
        assertEquals("IllegalArgumentException", errOut.unwrapErr().field("kind"));
        String errMsg = String.valueOf(errOut.unwrapErr().field("msg"));
        assertEquals("Corrupt font table", errMsg);
        assertFalse(errMsg.contains("Internal.java"));

        Outcome<Opt<Object>> missingOp = pdfAdapter.call("nonExistent", List.of());
        assertTrue(missingOp.isErr());
        assertEquals("UnsupportedOp", missingOp.unwrapErr().field("kind"));
    }

    @Test
    void replayCapsulePseudonymizesPiiReplaysUnder5msAndDetectsCapsuleDrift() throws Exception {
        SchemaDescriptor admitReqSchema = SchemaDescriptor.builder("AdmitReq")
                .field(FieldDescriptor.str("code", true, 1, 32, "^[A-Za-z0-9._-]+$"))
                .field(FieldDescriptor.builder("patientCode", dev.rosetta.runtime.core.FieldKind.STR)
                        .required(true).minLen(16).maxLen(16).pattern("^[A-Z]{6}[0-9]{2}[A-Z][0-9]{2}[A-Z][0-9]{3}[A-Z]$")
                        .sensitivity(Sensitivity.PII).build())
                .field(FieldDescriptor.builder("apiSecret", dev.rosetta.runtime.core.FieldKind.STR)
                        .required(true).minLen(1).maxLen(64)
                        .sensitivity(Sensitivity.SECRET).build())
                .field(FieldDescriptor.str("title", true, 1, 120, ".*\\S.*"))
                .field(FieldDescriptor.dec("amount", true, null, BigDecimal.ZERO))
                .build();

        DagIndex.ArtifactDagInfo dagInfo = new DagIndex.ArtifactDagInfo(
                "Record.AdmitCreate",
                "h:admitv1",
                List.of(
                        new DagIndex.NodeDagInfo("req", 0, List.of(), Map.of()),
                        new DagIndex.NodeDagInfo("id", 1, List.of("req"), Map.of()),
                        new DagIndex.NodeDagInfo("now", 2, List.of("req"), Map.of()),
                        new DagIndex.NodeDagInfo("ins", 3, List.of("req", "id", "now"), Map.of())
                ),
                admitReqSchema.sensitivityMap()
        );
        DagIndex dagIndex = new DagIndex("0.1", Map.of("Record.AdmitCreate", dagInfo));

        ArtifactInvoker unpatchedArtifact = (ports, trace, triggerInput) -> {
            trace.enterNode("req", 0);
            Outcome<HttpReq> b = ports.http().bind(triggerInput, null, null, admitReqSchema);
            if (b.isErr()) {
                return ports.http().fail(422, "VALIDATION_ERROR", "VALIDATION", "Invalid input", List.of());
            }
            HttpReq req = trace.traceNode("req", 0, b.unwrap());
            Map<String, Object> body = req.bodyMap();

            trace.enterNode("id", 1);
            UUID id = trace.traceNode("id", 1, ports.id().uuid());
            trace.enterNode("now", 2);
            Instant now = trace.traceNode("now", 2, ports.clock().now());

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id.toString());
            row.put("code", body.get("code"));
            row.put("title", body.get("title"));
            row.put("amount", body.get("amount"));
            row.put("status", "DRAFT");
            row.put("version", 1);
            row.put("created_at", now);
            row.put("updated_at", now);

            trace.enterNode("ins", 3);
            Outcome<Map<String, Object>> ins = ports.db().insert(null, "records", row);
            if (ins.isErr()) {
                return ports.http().fail(500, "INTERNAL_ERROR", "INTERNAL", "Unhandled DB error", List.of());
            }
            return ports.http().reply(201, ins.unwrap());
        };

        // 1. Record fault against real H2 with FLT-1 CHECK constraint, then shut down H2 completely!
        String ddl = Files.readString(
                Path.of("..", "benchmarks", "bench-01-terminals", "spec", "schema.sql"),
                StandardCharsets.UTF_8
        );
        String url = "jdbc:h2:mem:cap_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
        PrivacyScrubber scrubber = new PrivacyScrubber("capsule-hmac-secret-key");
        String capsuleJson;

        try (JdbcDbPort liveDb = JdbcDbPort.create(url, "sa", "", ddl)) {
            try (Connection c = liveDb.dataSource().getConnection(); Statement st = c.createStatement()) {
                st.execute("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> 'FORBIDDEN')");
            }
            FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-24T12:00:00Z"));
            EvidenceVector basePorts = new EvidenceVector(
                    new StandardHttpPort("/records", clock),
                    liveDb,
                    new MemFsPort(),
                    clock,
                    new SeqUuidPort(7L),
                    HashPort.sha256()
            );

            HttpIngress liveIngress = new HttpIngress(
                    "POST",
                    "/records",
                    Map.of(),
                    Map.of(),
                    "{\"code\":\"CAP-1\",\"patientCode\":\"RSSMRA80A01H501U\",\"apiSecret\":\"top-secret-token-77\",\"title\":\"FORBIDDEN\",\"amount\":42.50}",
                    Map.of("Authorization", "Bearer jwt-secret-xyz")
            );

            ExecutionTraceBuffer liveTrace = new ExecutionTraceBuffer();
            EvidenceVector tracedPorts = TracingPorts.wrap(basePorts, liveTrace);
            HttpOut liveOut = (HttpOut) unpatchedArtifact.invoke(tracedPorts, liveTrace, liveIngress);
            assertEquals(500, liveOut.status());

            ReplayCapsule recorded = ReplayCapsuleRecorder.recordFault(
                    "Record.AdmitCreate", "h:admitv1", 7L, liveIngress, liveTrace, dagIndex, scrubber);
            capsuleJson = recorded.toJson();
        }

        // 2. Verify GDPR privacy guarantees on serialized ReplayCapsule JSON
        assertFalse(capsuleJson.contains("RSSMRA80A01H501U"), "Plaintext PII fiscal code must NEVER be persisted in ReplayCapsule!");
        assertFalse(capsuleJson.contains("top-secret-token-77"), "Plaintext @secret field must NEVER be persisted!");
        assertFalse(capsuleJson.contains("jwt-secret-xyz"), "Authorization header must be redacted!");
        assertTrue(capsuleJson.contains("[REDACTED]"));

        // 3. Rehydrate ReplayCapsule purely from JSON (H2 is closed!) and verify < 5 ms reproduction
        ReplayCapsule rehydrated = ReplayCapsule.fromJson(capsuleJson);
        // Warmup JIT / Jackson once, then measure strict < 5 ms execution
        ReplayRunner.replay(unpatchedArtifact, rehydrated, dagIndex, scrubber);
        ReplayRunner.ReplayResult faultReplay = ReplayRunner.replay(unpatchedArtifact, rehydrated, dagIndex, scrubber);

        assertTrue(faultReplay.durationMillis() < 5.0,
                () -> "Replay exceeded 5 ms budget: " + faultReplay.durationMillis() + " ms");
        HttpOut replayedOut = (HttpOut) faultReplay.output();
        assertEquals(500, replayedOut.status(), "Format-preserving pseudonymized PII must pass regex validation and reproduce exact DB fault!");
        assertNotNull(faultReplay.diagnostic());
        assertEquals("DB_CONSTRAINT", faultReplay.diagnostic().code());
        assertEquals("Record.AdmitCreate#ins", faultReplay.diagnostic().origin());

        // 4. Verify patched artifact (mapping Check -> 422) passes replay in < 5 ms with zero fault diagnostic
        ArtifactInvoker patchedArtifact = (ports, trace, triggerInput) -> {
            trace.enterNode("req", 0);
            HttpReq req = trace.traceNode("req", 0, ports.http().bind(triggerInput, null, null, admitReqSchema).unwrap());
            trace.enterNode("id", 1);
            UUID id = trace.traceNode("id", 1, ports.id().uuid());
            trace.enterNode("now", 2);
            Instant now = trace.traceNode("now", 2, ports.clock().now());
            Map<String, Object> row = Map.of(
                    "id", id.toString(),
                    "code", req.bodyMap().get("code"),
                    "title", req.bodyMap().get("title"),
                    "amount", req.bodyMap().get("amount"),
                    "status", "DRAFT",
                    "version", 1,
                    "created_at", now,
                    "updated_at", now
            );
            trace.enterNode("ins", 3);
            Outcome<Map<String, Object>> ins = ports.db().insert(null, "records", row);
            if (ins instanceof Outcome.Err<Map<String, Object>> err && "Check".equals(err.variant())) {
                return ports.http().fail(422, "VALIDATION_ERROR", "VALIDATION", "Forbidden title", List.of());
            }
            return ports.http().reply(201, ins.unwrap());
        };
        ReplayRunner.ReplayResult patchedReplay = ReplayRunner.replay(patchedArtifact, rehydrated, dagIndex, scrubber);
        assertTrue(patchedReplay.durationMillis() < 5.0);
        assertEquals(422, ((HttpOut) patchedReplay.output()).status());
        assertNull(patchedReplay.diagnostic());

        // 5. Verify CAPSULE_DRIFT detection if (nodeId, port, op) sequence diverges
        ArtifactInvoker divergedArtifact = (ports, trace, triggerInput) -> {
            trace.enterNode("unexpected_lookup", 1);
            ports.db().deleteById("records", UUID.randomUUID());
            return ports.http().empty(204);
        };
        ReplayRunner.ReplayResult driftResult = ReplayRunner.replay(divergedArtifact, rehydrated, dagIndex, scrubber);
        assertTrue(driftResult.durationMillis() < 5.0);
        assertNull(driftResult.output());
        assertNotNull(driftResult.diagnostic());
        assertEquals("CAPSULE_DRIFT", driftResult.diagnostic().code());
    }
}
