package dev.rosetta.runtime.port.db;

import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Values;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class JdbcDbPortTest {

    private JdbcDbPort db;
    private String schemaDdl;

    @BeforeEach
    void setUp() throws IOException {
        schemaDdl = Files.readString(
                Path.of("..", "benchmarks", "bench-01-terminals", "spec", "schema.sql"),
                StandardCharsets.UTF_8
        );
        String url = "jdbc:h2:mem:test_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1";
        db = JdbcDbPort.create(url, "sa", "", schemaDdl);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void silentSlf4jProviderSuppressesStderrNoiseAndSchemaMigratorIsIdempotent() {
        PrintStream origErr = System.err;
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(capturedErr));
        try {
            LoggerFactory.getLogger(JdbcDbPortTest.class).warn("Must be silently discarded");
            SchemaMigrator.migrate(db.dataSource(), schemaDdl);
        } finally {
            System.setErr(origErr);
        }
        String stderrText = capturedErr.toString(StandardCharsets.UTF_8);
        assertFalse(stderrText.contains("SLF4J"), () -> "Unexpected SLF4J output: " + stderrText);
        assertEquals("", stderrText.trim());
    }

    @Test
    void insertGetUniqueCheckFkAndDeleteSemantics() throws Exception {
        UUID id1 = UUID.fromString("00000000-0000-4000-8000-000000000001");
        Instant now = Instant.parse("2026-11-24T08:00:00Z");

        Outcome<Map<String, Object>> inserted = db.insert(null, "records", rowMap(id1, "REC-100", "Valid Title", "49.95", "DRAFT", 1, now));
        assertTrue(inserted.isOk());
        assertEquals("REC-100", inserted.unwrap().get("code"));
        assertEquals(0, new BigDecimal("49.95").compareTo(Values.asDec(inserted.unwrap().get("amount"))));
        assertEquals(now, inserted.unwrap().get("created_at"));

        // Duplicate code -> Unique with uq_records_code
        UUID id2 = UUID.fromString("00000000-0000-4000-8000-000000000002");
        Outcome<Map<String, Object>> dup = db.insert(null, "records", rowMap(id2, "REC-100", "Other", "10.00", "DRAFT", 1, now));
        assertTrue(dup.isErr());
        assertEquals("Unique", dup.unwrapErr().variant());
        assertEquals("uq_records_code", dup.unwrapErr().field("constraint"));
        assertEquals("code", dup.unwrapErr().field("field"));

        // Inject FLT-1 unmapped CHECK constraint -> Check with ck_flt1_forbidden_title
        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> 'FORBIDDEN')");
        }
        Outcome<Map<String, Object>> checkFail = db.insert(
                null, "records", rowMap(id2, "REC-200", "FORBIDDEN", "15.00", "DRAFT", 1, now));
        assertTrue(checkFail.isErr());
        assertEquals("Check", checkFail.unwrapErr().variant());
        assertEquals("ck_flt1_forbidden_title", checkFail.unwrapErr().field("constraint"));
        assertEquals("23514", checkFail.unwrapErr().causeMeta().get("sql"));

        // Foreign key conflict -> FkConflict
        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE record_audit (
                        id VARCHAR(36) PRIMARY KEY,
                        record_id VARCHAR(36) NOT NULL,
                        CONSTRAINT fk_audit_record FOREIGN KEY (record_id) REFERENCES records(id)
                    )
                    """);
            st.execute("INSERT INTO record_audit (id, record_id) VALUES ('aud-1', '" + id1 + "')");
        }
        Outcome<Boolean> fkDel = db.deleteById("records", id1);
        assertTrue(fkDel.isErr());
        assertEquals("FkConflict", fkDel.unwrapErr().variant());

        try (Connection c = db.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM record_audit");
        }

        // Delete existing -> Ok(true), second delete -> NotFound
        Outcome<Boolean> delOk = db.deleteById("records", id1);
        assertTrue(delOk.isOk());
        assertEquals(Boolean.TRUE, delOk.unwrap());

        Outcome<Boolean> delMissing = db.deleteById("records", id1);
        assertTrue(delMissing.isErr());
        assertEquals("NotFound", delMissing.unwrapErr().variant());

        Outcome<Map<String, Object>> getMissing = db.getById(null, "records", id1, false);
        assertTrue(getMissing.isErr());
        assertEquals("NotFound", getMissing.unwrapErr().variant());
    }

    @Test
    void deterministicPaginationWithCreatedAtDescAndIdAscTieBreaker() {
        Instant t1 = Instant.parse("2026-11-24T08:00:00Z");
        Instant t2 = Instant.parse("2026-11-24T09:00:00Z");

        UUID idA = UUID.fromString("00000000-0000-4000-8000-00000000000a");
        UUID idB = UUID.fromString("00000000-0000-4000-8000-00000000000b");
        UUID idC = UUID.fromString("00000000-0000-4000-8000-00000000000c");

        // Insert idB before idA at same timestamp t2 to prove ORDER BY id ASC tie-breaker
        assertTrue(db.insert(null, "records", rowMap(idB, "CODE-B", "Title B", "10.00", "ACTIVE", 1, t2)).isOk());
        assertTrue(db.insert(null, "records", rowMap(idA, "CODE-A", "Title A", "10.00", "ACTIVE", 1, t2)).isOk());
        assertTrue(db.insert(null, "records", rowMap(idC, "CODE-C", "Title C", "10.00", "DRAFT", 1, t1)).isOk());

        Outcome<PageResult<Map<String, Object>>> p0 = db.queryPage(
                "records", Map.of("status", Opt.none()), "created_at DESC, id ASC", 0, 2);
        assertTrue(p0.isOk());
        PageResult<Map<String, Object>> page0 = p0.unwrap();
        assertEquals(3L, page0.totalItems());
        assertEquals(2, page0.totalPages());
        assertEquals(2, page0.items().size());
        assertEquals(idA.toString(), page0.items().get(0).get("id"));
        assertEquals(idB.toString(), page0.items().get(1).get("id"));

        Outcome<PageResult<Map<String, Object>>> activeOnly = db.queryPage(
                "records", Map.of("status", Opt.some("ACTIVE")), "created_at DESC, id ASC", 0, 20);
        assertEquals(2L, activeOnly.unwrap().totalItems());
        assertEquals(1, activeOnly.unwrap().totalPages());
    }

    @Test
    void transactionRollbackDiscardsUncommittedInserts() {
        UUID id = UUID.fromString("00000000-0000-4000-8000-000000000099");
        Instant now = Instant.parse("2026-11-24T08:00:00Z");

        TxHandle tx = db.txBegin().unwrap();
        assertTrue(db.insert(tx, "records", rowMap(id, "TX-ROLL", "Rollback Test", "5.00", "DRAFT", 1, now)).isOk());
        assertTrue(db.getById(tx, "records", id, true).isOk());
        db.txRollbackQuietly(tx);
        assertTrue(tx.isCompleted());

        assertEquals("NotFound", db.getById(null, "records", id, false).unwrapErr().variant());
    }

    @Test
    void eightVirtualThreadsConcurrentUpdateOptimisticRaceFlt3a() throws Exception {
        UUID id = UUID.fromString("00000000-0000-4000-8000-000000000300");
        Instant t0 = Instant.parse("2026-11-24T08:00:00Z");
        assertTrue(db.insert(null, "records", rowMap(id, "RACE-1", "Initial", "100.00", "DRAFT", 1, t0)).isOk());

        int racers = 8;
        CyclicBarrier startGate = new CyclicBarrier(racers);
        List<Future<Outcome<Map<String, Object>>>> futures = new ArrayList<>(racers);

        try (ExecutorService vexec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < racers; i++) {
                final int worker = i;
                Callable<Outcome<Map<String, Object>>> task = () -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    Map<String, Object> updatedCols = Map.of(
                            "title", "Winner-" + worker,
                            "amount", new BigDecimal("125.50"),
                            "status", "ACTIVE",
                            "updated_at", t0.plusSeconds(worker + 1)
                    );
                    return db.updateOptimistic(null, "records", id, 1, updatedCols);
                };
                futures.add(vexec.submit(task));
            }
        }

        int okCount = 0;
        int conflictCount = 0;
        for (Future<Outcome<Map<String, Object>>> f : futures) {
            Outcome<Map<String, Object>> out = f.get(5, TimeUnit.SECONDS);
            if (out instanceof Outcome.Ok<Map<String, Object>> ok) {
                okCount++;
                assertEquals(2, Values.asInt(ok.value().get("version")));
            } else {
                Outcome.Err<Map<String, Object>> err = out.unwrapErr();
                assertEquals("VersionConflict", err.variant(), () -> "Unexpected error variant: " + err);
                assertEquals(1, err.field("expected"));
                assertEquals(2, err.field("actual"));
                conflictCount++;
            }
        }

        assertEquals(1, okCount, "Exactly 1 Virtual Thread must win the optimistic lock");
        assertEquals(7, conflictCount, "Remaining 7 Virtual Threads must receive VersionConflict (409)");

        // Missing row on updateOptimistic -> NotFound (404)
        UUID missingId = UUID.fromString("00000000-0000-4000-8000-ffffffffffff");
        Outcome<Map<String, Object>> missingUpd = db.updateOptimistic(
                null, "records", missingId, 1, Map.of("title", "Ghost", "updated_at", t0));
        assertEquals("NotFound", missingUpd.unwrapErr().variant());
    }

    @Test
    void postgresSqlExceptionNormalizationTxCommitAndFromEnvFactory() throws Exception {
        // PostgreSQL-formatted SQLExceptions
        SQLException pgUnique = new SQLException(
                "ERROR: duplicate key value violates unique constraint \"uq_records_code\"\n  Detail: Key (code)=(R1) already exists.",
                "23505");
        Outcome.Err<Object> uq = DbErrorMapper.map(pgUnique, "records");
        assertEquals("Unique", uq.variant());
        assertEquals("uq_records_code", uq.field("constraint"));
        assertEquals("code", uq.field("field"));

        SQLException pgCheck = new SQLException(
                "ERROR: new row for relation \"records\" violates check constraint \"ck_flt1_forbidden_title\"",
                "23514");
        Outcome.Err<Object> ck = DbErrorMapper.map(pgCheck, "records");
        assertEquals("Check", ck.variant());
        assertEquals("ck_flt1_forbidden_title", ck.field("constraint"));

        SQLException pgFk = new SQLException(
                "ERROR: update or delete violates foreign key constraint \"fk_child_parent\"",
                "23503");
        Outcome.Err<Object> fk = DbErrorMapper.map(pgFk, "records");
        assertEquals("FkConflict", fk.variant());
        assertEquals("fk_child_parent", fk.field("constraint"));

        SQLException pgConn = new SQLException("Connection refused", "08001");
        Outcome.Err<Object> io = DbErrorMapper.map(pgConn, "records");
        assertEquals("DbIo", io.variant());
        assertEquals("08001", io.field("sqlstate"));
        assertEquals(Boolean.TRUE, io.causeMeta().get("retryable"));

        // Explicit txBegin + txCommit + try-with-resources close + DbPort.txRollbackQuietly(Object)
        UUID id = UUID.fromString("00000000-0000-4000-8000-000000000777");
        Instant now = Instant.parse("2026-11-24T08:00:00Z");
        try (TxHandle tx = db.txBegin().unwrap()) {
            assertNotNull(tx.txId());
            assertTrue(db.insert(Opt.some(tx), "records", rowMap(id, "TX-OK", "Committed", "10.00", "DRAFT", 1, now)).isOk());
            assertTrue(db.txCommit(tx).unwrap());
            assertFalse(db.txCommit(tx).isOk());
        }
        ((DbPort) db).txRollbackQuietly((Object) null);
        assertTrue(db.getById(Opt.none(), "records", id, false).isOk());

        // Single-quoted semicolons and comments in SchemaMigrator
        var stmts = SchemaMigrator.splitSqlStatements("-- comment\nSELECT 'a;b''c'; SELECT 1;");
        assertEquals(2, stmts.size());

        try (JdbcDbPort envDb = JdbcDbPort.fromEnv(schemaDdl)) {
            assertNotNull(envDb.dataSource());
        }
    }

    private static Map<String, Object> rowMap(
            UUID id,
            String code,
            String title,
            String amount,
            String status,
            int version,
            Instant ts
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("code", code);
        m.put("title", title);
        m.put("amount", new BigDecimal(amount));
        m.put("status", status);
        m.put("version", version);
        m.put("created_at", ts);
        m.put("updated_at", ts);
        return m;
    }
}
