package dev.rosetta.runtime.port.mem;

import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.support.Bench01TestArtifacts;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MemPortsPureSuiteTest {

    @Test
    @SuppressWarnings("unchecked")
    void allSixBench01OperationsExecutePurelyInMemoryUnder200Ms() {
        long startNanos = System.nanoTime();

        FixedClockPort clock = new FixedClockPort(Instant.parse("2026-06-01T09:00:00Z"), Duration.ofSeconds(1));
        SeqUuidPort ids = new SeqUuidPort(100L);
        MemDbPort db = MemDbPort.forBench01();
        MemFsPort fs = new MemFsPort();
        MemHttpPort http = new MemHttpPort(clock);

        EvidenceVector ports = new EvidenceVector(http, db, fs, clock, ids, JvmSha256Port.INSTANCE);

        ArtifactInvoker create = Bench01TestArtifacts.createRecord();
        ArtifactInvoker list = Bench01TestArtifacts.listRecords();
        ArtifactInvoker get = Bench01TestArtifacts.getRecordById();
        ArtifactInvoker update = Bench01TestArtifacts.updateRecord();
        ArtifactInvoker delete = Bench01TestArtifacts.deleteRecord();
        ArtifactInvoker export = Bench01TestArtifacts.exportRecord();

        // 1. Create two records
        HttpOut c1 = invoke(create, ports, HttpIngress.of(
                "POST", "/records", Map.of(), Map.of(),
                "{\"code\":\"MEM-1\",\"title\":\"First Mem\",\"amount\":12.50}"));
        assertEquals(201, c1.status());
        String id1 = Values.asString(Values.asMap(c1.body()).get("id"));

        HttpOut c2 = invoke(create, ports, HttpIngress.of(
                "POST", "/records", Map.of(), Map.of(),
                "{\"code\":\"MEM-2\",\"title\":\"Second Mem\",\"amount\":99.00}"));
        assertEquals(201, c2.status());
        String id2 = Values.asString(Values.asMap(c2.body()).get("id"));

        // Duplicate code -> 409
        HttpOut dup = invoke(create, ports, HttpIngress.of(
                "POST", "/records", Map.of(), Map.of(),
                "{\"code\":\"MEM-1\",\"title\":\"Dup\",\"amount\":5.00}"));
        assertEquals(409, dup.status());

        // 2. Get by ID (200 & 404)
        HttpOut g1 = invoke(get, ports, HttpIngress.of(
                "GET", "/records/" + id1, Map.of("id", id1), Map.of(), ""));
        assertEquals(200, g1.status());
        assertEquals("MEM-1", Values.asMap(g1.body()).get("code"));

        HttpOut g404 = invoke(get, ports, HttpIngress.of(
                "GET", "/records/00000000-0000-4000-8000-000000009999",
                Map.of("id", "00000000-0000-4000-8000-000000009999"), Map.of(), ""));
        assertEquals(404, g404.status());

        // 3. Update optimistic (200 -> version 2, stale expectedVersion 1 -> 409)
        HttpOut u1 = invoke(update, ports, HttpIngress.of(
                "PUT", "/records/" + id1, Map.of("id", id1), Map.of(),
                "{\"title\":\"Updated Mem\",\"amount\":25.00,\"status\":\"ACTIVE\",\"expectedVersion\":1}"));
        assertEquals(200, u1.status());
        assertEquals(2, Values.asInt(Values.asMap(u1.body()).get("version")));

        HttpOut uConflict = invoke(update, ports, HttpIngress.of(
                "PUT", "/records/" + id1, Map.of("id", id1), Map.of(),
                "{\"title\":\"Stale\",\"amount\":30.00,\"status\":\"ARCHIVED\",\"expectedVersion\":1}"));
        assertEquals(409, uConflict.status());

        // 4. List paginated (created_at DESC + status filter)
        HttpOut allPage = invoke(list, ports, HttpIngress.of("GET", "/records", Map.of(), Map.of(), ""));
        assertEquals(200, allPage.status());
        PageResult<Map<String, Object>> prAll = (PageResult<Map<String, Object>>) allPage.body();
        assertEquals(2L, prAll.totalItems());
        assertEquals(id2, prAll.items().get(0).get("id")); // c2 created after c1

        HttpOut activePage = invoke(list, ports, HttpIngress.of(
                "GET", "/records", Map.of(), Map.of("status", "ACTIVE"), ""));
        PageResult<Map<String, Object>> prActive = (PageResult<Map<String, Object>>) activePage.body();
        assertEquals(1L, prActive.totalItems());
        assertEquals(id1, prActive.items().get(0).get("id"));

        // 5. Export atomic file to MemFsPort + directory obstacle simulation (503)
        HttpOut expOk = invoke(export, ports, HttpIngress.of(
                "POST", "/records/" + id1 + "/export", Map.of("id", id1), Map.of(), ""));
        assertEquals(200, expOk.status());
        String exportedName = "record-" + id1 + ".json";
        assertTrue(fs.readFileUtf8(exportedName).orElse("").contains("Updated Mem"));

        fs.addDirectoryObstacle("record-" + id2 + ".json/blocker.txt");
        HttpOut expBlocked = invoke(export, ports, HttpIngress.of(
                "POST", "/records/" + id2 + "/export", Map.of("id", id2), Map.of(), "{}"));
        assertEquals(503, expBlocked.status());

        // 6. Delete (204 -> subsequent Get 404)
        HttpOut del1 = invoke(delete, ports, HttpIngress.of(
                "DELETE", "/records/" + id1, Map.of("id", id1), Map.of(), ""));
        assertEquals(204, del1.status());
        assertNull(del1.body());

        HttpOut gAfterDel = invoke(get, ports, HttpIngress.of(
                "GET", "/records/" + id1, Map.of("id", id1), Map.of(), ""));
        assertEquals(404, gAfterDel.status());

        // Verify MemDbPort rollback + seeded fault injection
        TxHandle tx = db.txBegin().unwrap();
        db.txRollbackQuietly(tx);
        assertTrue(tx.isCompleted());

        db.injectNextFault(Outcome.err("DbIo", Map.of("sqlstate", "08006", "msg", "Simulated drop")));
        HttpOut faultedList = invoke(list, ports, HttpIngress.of("GET", "/records", Map.of(), Map.of(), ""));
        assertEquals(500, faultedList.status());

        double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0;
        assertTrue(elapsedMs < 200.0, () -> "Pure in-memory suite exceeded 200 ms SLA: " + elapsedMs + " ms");
    }

    private static HttpOut invoke(ArtifactInvoker invoker, EvidenceVector ports, HttpIngress ingress) {
        ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
        EvidenceVector reqPorts = ports.withHttp(ports.http().withRequestContext(ingress.rawPath(), ports.clock()));
        return (HttpOut) invoker.invoke(reqPorts, trace, ingress);
    }
}
