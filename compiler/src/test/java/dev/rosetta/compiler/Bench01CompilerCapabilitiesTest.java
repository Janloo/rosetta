package dev.rosetta.compiler;

import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.jvm.RuntimeSupportTemplate;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.JvmSha256Port;
import dev.rosetta.runtime.port.mem.MemDbPort;
import dev.rosetta.runtime.port.mem.MemFsPort;
import dev.rosetta.runtime.port.mem.MemHttpPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Bench01CompilerCapabilitiesTest {

    private static final String BENCH01_CAPABILITIES_ROS = """
            module bench01_caps

            schema RecordStatus = enum[DRAFT, ACTIVE, ARCHIVED]

            @table("records")
            schema RecordItem {
              @pk id: uuid,
              @unique("uq_records_code") code: str(1..32, ~"^[A-Za-z0-9._-]+$"),
              title: str(1..120, ~"^.*\\\\S.*$"),
              amount: dec(>0),
              status: RecordStatus,
              version: int(>=1) = 1,
              createdAt: time,
              updatedAt: time
            }

            @table("audit_entries")
            schema AuditEntry {
              @pk id: uuid,
              message: str(1..200)
            }

            schema CreateReq = pick[RecordItem, code, title, amount]

            artifact Record.CreateWithLocation [Http, Db, Clock, Id] -> HttpOut {
              on http POST "/records"
              body = Http.bind[CreateReq]("body")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              id = Id.uuid()
              now = Clock.now()
              row = {id: id, code: body.code, title: body.title, amount: body.amount, status: DRAFT, version: 1, createdAt: now, updatedAt: now}
              saved = Db.insert[RecordItem]("records", row)
                | Unique(constraint) -> Http.fail(409, "DUPLICATE_CODE", constraint)
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              emit Http.reply(201, saved, {Location: "/records/" + id})
            }

            artifact Record.ExportJson [Http, Db, Fs, Clock] -> HttpOut {
              on http POST "/records/{id}/export"
              id = Http.bind[uuid]("path.id")
                | BadRequest(msg) -> Http.fail(400, "BAD_REQUEST", msg)
                | Invalid(errors) -> Http.fail(422, "VALIDATION_ERROR", errors)
              found = Db.get[RecordItem]("records", id)
                | NotFound -> Http.fail(404, "RECORD_NOT_FOUND", "Not found")
                | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", msg)
              now = Clock.now()
              fileName = "record-" + id + ".json"
              payload = {record: found, exportedAt: now, tag: "v" + 1}
              written = Fs.writeAtomic(fileName, payload)
                | FsIo(errno, msg) -> Http.fail(503, "EXPORT_IO_ERROR", msg)
              emit Http.reply(200, {fileName: fileName, bytesWritten: written})
            }

            artifact Str.ConcatAll [Id, Clock] -> str {
              on call(n: int, d: dec, flag: bool, st: RecordStatus)
              id = Id.uuid()
              now = Clock.now()
              out = "/records/" + id + ":" + n + ":" + d + ":" + flag + ":" + st + ":" + now + ":" + (id + ".json")
              emit out
            }
            """;

    private final RosettaCompiler compiler = new RosettaCompiler();

    @Test
    @SuppressWarnings("unchecked")
    void supportsStrUuidConcatLocationHeaderAndStructuredJsonFsWriteAtomic(@TempDir Path tempDir) throws Exception {
        Path jarPath = tempDir.resolve("bench01-caps.jar");
        CompiledJvmUnit unit = compiler.compileToJar("bench01_caps.ros", BENCH01_CAPABILITIES_ROS, jarPath);

        // Verify emitted bytecode with external java -Xverify:all
        Process verifyProc = new ProcessBuilder(
                resolveJdkTool("java"),
                "-Xverify:all",
                "-Djdk.tracePinnedThreads=full",
                "-jar",
                jarPath.toString(),
                "--verify"
        ).redirectErrorStream(true).start();
        String verifyOut = new String(verifyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, verifyProc.waitFor(), "java -Xverify:all failed:\n" + verifyOut);
        assertTrue(verifyOut.contains("ROSETTA_VERIFY_OK:bench01_caps"), "Unexpected verify output:\n" + verifyOut);
        assertFalse(verifyOut.contains("onPinned"), "Detected Virtual Thread pinning:\n" + verifyOut);

        ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
        Class<?> mainCls = cl.loadClass(unit.mainClassBinaryName());
        Map<String, ArtifactInvoker> artifacts =
                (Map<String, ArtifactInvoker>) mainCls.getMethod("artifacts").invoke(null);

        FixedClockPort fixedClock = FixedClockPort.utc2026();
        SeqUuidPort seqId = new SeqUuidPort(1L);
        MemDbPort memDb = new MemDbPort();
        memDb.addUniqueConstraint("records", "code", "uq_records_code");
        MemFsPort memFs = new MemFsPort();

        EvidenceVector ports = EvidenceVector.builder()
                .http(new MemHttpPort(fixedClock))
                .db(memDb)
                .fs(memFs)
                .clock(fixedClock)
                .id(seqId)
                .hash(JvmSha256Port.INSTANCE)
                .build();

        // 1. POST /records -> 201 with Location: "/records/" + id header
        HttpOut created = (HttpOut) artifacts.get("Record.CreateWithLocation").invoke(
                ports,
                new ExecutionTraceBuffer(),
                new HttpIngress("POST", "/records", Map.of(), Map.of(),
                        "{\"code\":\"REC-01\",\"title\":\"Bench Item\",\"amount\":42.50}", Map.of())
        );
        assertEquals(201, created.status());
        Map<String, Object> createdBody = Values.asMap(created.body());
        UUID createdId = Values.asUuid(createdBody.get("id"));
        assertEquals("/records/" + createdId, created.headers().get("Location"));

        // 2. POST /records/{id}/export -> Fs.writeAtomic serializes structured record via StrictJsonCodec
        HttpOut exported = (HttpOut) artifacts.get("Record.ExportJson").invoke(
                ports,
                new ExecutionTraceBuffer(),
                new HttpIngress("POST", "/records/" + createdId + "/export",
                        Map.of("id", createdId.toString()), Map.of(), "", Map.of())
        );
        assertEquals(200, exported.status());
        String expectedFile = "record-" + createdId + ".json";
        byte[] actualBytes = memFs.readFile(expectedFile).orElseThrow();

        Map<String, Object> expectedPayload = new java.util.LinkedHashMap<>();
        expectedPayload.put("record", createdBody);
        expectedPayload.put("exportedAt", fixedClock.now());
        expectedPayload.put("tag", "v1");
        byte[] expectedBytes = StrictJsonCodec.writeBytes(expectedPayload);
        assertArrayEquals(expectedBytes, actualBytes);

        // Verify valid JSON structure round-trips cleanly
        Map<String, Object> parsedExport = StrictJsonCodec.readMap(new String(actualBytes, StandardCharsets.UTF_8));
        assertEquals("v1", parsedExport.get("tag"));
        assertEquals(fixedClock.now().toString(), parsedExport.get("exportedAt"));
        Map<String, Object> parsedRecord = Values.asMap(parsedExport.get("record"));
        assertEquals("REC-01", parsedRecord.get("code"));

        // 3. Verify str concatenation with uuid, int, dec, bool, enum, time (both left and right str)
        UUID nextUuid = new SeqUuidPort(1L, 1L).uuid();
        Object concatOut = artifacts.get("Str.ConcatAll").invoke(
                ports,
                new ExecutionTraceBuffer(),
                new Object[]{7, new java.math.BigDecimal("12.5"), true, "ACTIVE"}
        );
        assertEquals(
                "/records/" + nextUuid + ":7:12.5:true:ACTIVE:" + fixedClock.now() + ":" + nextUuid + ".json",
                concatOut
        );
    }

    @Test
    void rejectsNonStringHeaderValuesAndInvalidStringConcatAtCompileTime() {
        String badHeaderValue = """
                module bad_headers

                artifact Bad.Headers [Http] -> HttpOut {
                  on http GET "/bad"
                  emit Http.reply(201, {ok: true}, {Location: 123})
                }
                """;
        RosettaCompileException headerEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("bad_headers.ros", badHeaderValue)
        );
        assertEquals("TYPE", headerEx.primaryDiagnostic().stage());
        assertEquals("CONTRACT", headerEx.primaryDiagnostic().code());

        String badConcat = """
                module bad_concat

                artifact Bad.Concat [] -> str {
                  on call()
                  x = "prefix-" + {a: 1}
                  emit x
                }
                """;
        RosettaCompileException concatEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("bad_concat.ros", badConcat)
        );
        assertEquals("TYPE", concatEx.primaryDiagnostic().stage());
        assertEquals("CONTRACT", concatEx.primaryDiagnostic().code());
    }

    @Test
    void fsWriteAtomicPreservesByteArrayStringAndSerializesListAsJson() {
        MemFsPort memFs = new MemFsPort();
        EvidenceVector ports = EvidenceVector.builder()
                .http(new MemHttpPort(FixedClockPort.utc2026()))
                .db(new MemDbPort())
                .fs(memFs)
                .clock(FixedClockPort.utc2026())
                .id(new SeqUuidPort(1L))
                .hash(JvmSha256Port.INSTANCE)
                .build();

        byte[] raw = new byte[]{1, 2, 3, 4};
        Outcome<Object> r1 = RuntimeSupportTemplate.fsWriteAtomic(ports, "raw.bin", raw);
        assertFalse(r1.isErr());
        assertArrayEquals(raw, memFs.readFile("raw.bin").orElseThrow());

        Outcome<Object> r2 = RuntimeSupportTemplate.fsWriteAtomic(ports, "plain.txt", "hello");
        assertFalse(r2.isErr());
        assertEquals("hello", memFs.readFileUtf8("plain.txt").orElseThrow());

        List<Object> items = List.of(Map.of("k", "v"), 42);
        Outcome<Object> r3 = RuntimeSupportTemplate.fsWriteAtomic(ports, "items.json", items);
        assertFalse(r3.isErr());
        assertArrayEquals(StrictJsonCodec.writeBytes(items), memFs.readFile("items.json").orElseThrow());
    }

    @Test
    void synthesizesCompositePaginationIndexAndExecutesCleanlyOnH2PostgresMode() throws Exception {
        CompiledJvmUnit unit = compiler.compileToJvm("bench01_caps.ros", BENCH01_CAPABILITIES_ROS);
        String ddl = unit.ddlSql();

        assertTrue(
                ddl.contains("CREATE INDEX IF NOT EXISTS \"idx_records_status_created\" ON \"records\" (\"status\", \"created_at\" DESC, \"id\" ASC);\n"),
                "Expected composite pagination index in synthesized DDL:\n" + ddl
        );
        assertFalse(
                ddl.contains("idx_audit_entries_status_created"),
                "Table without status/createdAt/id must not synthesize composite status_created index:\n" + ddl
        );

        String h2Url = "jdbc:h2:mem:bench01_idx_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        try (JdbcDbPort db = JdbcDbPort.create(h2Url, "sa", "", ddl);
             Connection conn = db.dataSource().getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES WHERE LOWER(TABLE_NAME) = 'records' AND LOWER(INDEX_NAME) = 'idx_records_status_created'");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "Expected idx_records_status_created index to exist in H2 catalog");
        }
    }

    private static String resolveJdkTool(String toolBaseName) {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve(toolBaseName + ".exe");
        if (Files.exists(exe)) {
            return exe.toAbsolutePath().toString();
        }
        return bin.resolve(toolBaseName).toAbsolutePath().toString();
    }
}
