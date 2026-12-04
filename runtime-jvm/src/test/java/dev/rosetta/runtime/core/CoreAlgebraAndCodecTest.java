package dev.rosetta.runtime.core;

import dev.rosetta.runtime.diag.DagIndex;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayCapsuleRecorder;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.ExtPortAdapter;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.TracingPorts;
import dev.rosetta.runtime.port.db.SqlIdentifiers;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.fs.FsWriteResult;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.MemDbPort;
import dev.rosetta.runtime.port.mem.MemFsPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CoreAlgebraAndCodecTest {

    @Test
    void optAndOutcomeAndValuesAlgebraInvariants() {
        assertThrows(NullPointerException.class, () -> Opt.some(null));
        assertSame(Opt.none(), Opt.ofNullable(null));

        Opt<String> some = Opt.ofNullable("hello");
        assertTrue(some.isSome());
        assertFalse(some.isNone());
        assertEquals("hello", some.unwrap());
        assertEquals("hello", some.orElse("x"));
        assertEquals("hello", some.orNull());
        assertEquals(5, some.map(String::length).unwrap());

        Opt<String> none = Opt.none();
        assertTrue(none.isNone());
        assertNull(none.orNull());
        assertEquals("fb", none.orElse("fb"));
        assertEquals("lazy", none.orElseGet(() -> "lazy"));
        assertTrue(none.map(String::length).isNone());
        assertThrows(NoSuchElementException.class, none::unwrap);

        Outcome<Integer> ok = Outcome.ok(42);
        assertTrue(ok.isOk());
        assertFalse(ok.isErr());
        assertEquals(42, ok.unwrap());
        assertThrows(NoSuchElementException.class, ok::unwrapErr);

        Outcome<Integer> err = Outcome.err("Boom", Map.of("k", "v"));
        assertTrue(err.isErr());
        assertEquals("Boom", err.unwrapErr().variant());
        assertEquals("v", err.unwrapErr().field("k"));
        assertThrows(NoSuchElementException.class, err::unwrap);

        // Values helpers & BigDecimal numerical equality
        assertTrue(Values.eq(new BigDecimal("20.5"), new BigDecimal("20.5000")));
        assertTrue(Values.eq(10, 10L));
        UUID u = UUID.randomUUID();
        assertTrue(Values.eq(u, u.toString()));
        assertEquals(12, Values.asInt("12"));
        assertEquals(99L, Values.asLong("99"));
        assertTrue(Values.asBool("true"));
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), Values.asTime("2026-01-01T00:00:00Z"));

        Map<String, Object> rec = Values.recordOf("a", 1, "b", "two");
        assertEquals(1, Values.getField(rec, "a"));
        PageResult<String> pr = new PageResult<>(List.of("x"), 0, 20, 1L, 1);
        assertEquals(1L, Values.getField(pr, "totalItems"));
        assertEquals(0, PageResult.computeTotalPages(0, 20));
        assertEquals(3, PageResult.computeTotalPages(41, 20));
    }

    @Test
    void strictJsonCodecSupportsNestedRecordsListsBytesTimeUuidAndOptSerialization() {
        SchemaDescriptor tagSchema = SchemaDescriptor.builder("Tag")
                .field(FieldDescriptor.str("key", true, 1, 16, "^[a-z]+$"))
                .field(FieldDescriptor.bool("active", true))
                .build();

        SchemaDescriptor docSchema = SchemaDescriptor.builder("Doc")
                .tableName("docs")
                .field(FieldDescriptor.builder("id", FieldKind.UUID).primaryKey(true).build())
                .field(FieldDescriptor.builder("createdAt", FieldKind.TIME).build())
                .field(FieldDescriptor.builder("payload", FieldKind.BYTES).build())
                .field(FieldDescriptor.list("tags", true, FieldDescriptor.record("tag", true, tagSchema)))
                .field(FieldDescriptor.opt("note", FieldDescriptor.str("note", false, 1, 20, null)))
                .field(FieldDescriptor.builder("score", FieldKind.DEC)
                        .minDec(BigDecimal.ZERO).maxDec(new BigDecimal("100.0")).build())
                .build();

        String b64 = Base64.getEncoder().encodeToString("rosetta".getBytes(StandardCharsets.UTF_8));
        String validJson = """
                {
                  "id": "550e8400-e29b-41d4-a716-446655440000",
                  "createdAt": "2026-11-24T08:30:00Z",
                  "payload": "%s",
                  "tags": [{"key": "alpha", "active": true}],
                  "score": 88.25
                }
                """.formatted(b64);

        Outcome<Map<String, Object>> decoded = StrictJsonCodec.decodeRequiredBody(
                validJson.getBytes(StandardCharsets.UTF_8), docSchema);
        assertTrue(decoded.isOk(), () -> "Errors: " + decoded);
        Map<String, Object> doc = decoded.unwrap();
        assertArrayEquals("rosetta".getBytes(StandardCharsets.UTF_8), Values.asBytes(doc.get("payload")));
        assertTrue(((Opt<?>) doc.get("note")).isNone());

        // Serialize map with Opt.none and Opt.some and Instant
        String outJson = StrictJsonCodec.writeString(Map.of(
                "optSome", Opt.some("present"),
                "optNone", Opt.none(),
                "ts", Instant.parse("2026-11-24T08:30:00Z")
        ));
        assertTrue(outJson.contains("\"optSome\":\"present\""));
        assertTrue(outJson.contains("\"optNone\":null"));
        assertTrue(outJson.contains("\"ts\":\"2026-11-24T08:30:00Z\""));

        // Reject short non-canonical UUID segments ("1-1-1-1-1")
        assertTrue(StrictJsonCodec.parseStrictUuid("1-1-1-1-1").isErr());

        // SqlIdentifiers strict validation
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifiers.requireValidIdentifier("records; DROP TABLE x", "table"));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifiers.parseOrderBy("created_at DESC; DROP TABLE x"));
        assertEquals("\"created_at\" DESC, \"id\" ASC", SqlIdentifiers.formatOrderBySql("created_at DESC, id ASC"));
    }

    @Test
    void replayRecordedPortHandlerCoversTransactionsPaginationFsAndExtPorts() {
        FixedClockPort clock = new FixedClockPort(Instant.parse("2026-11-24T15:00:00Z"));
        SeqUuidPort ids = new SeqUuidPort(5L);
        MemDbPort db = MemDbPort.forBench01();
        MemFsPort fs = new MemFsPort();
        ExtPortAdapter ext = ExtPortAdapter.builder("maven:org.example:hash:1.0")
                .op("tag", args -> "TAG-" + args.get(0))
                .build();

        EvidenceVector base = EvidenceVector.builder()
                .http(new StandardHttpPort(clock))
                .db(db)
                .fs(fs)
                .clock(clock)
                .id(ids)
                .hash(HashPort.sha256())
                .ext("TagLib", ext)
                .build();

        assertNotNull(ClockPort.system().now());
        assertNotNull(IdPort.random().uuid());

        ArtifactInvoker multiPortArtifact = (ports, trace, in) -> {
            trace.enterNode("id", 0);
            UUID u = ports.id().uuid();
            trace.enterNode("now", 1);
            Instant now = ports.clock().now();

            trace.enterNode("tx", 2);
            TxHandle tx = ports.db().txBegin().unwrap();
            try {
                trace.enterNode("ins", 3);
                ports.db().insert(tx, "records", Map.of(
                        "id", u, "code", "R-1", "title", "T", "amount", new BigDecimal("10.00"),
                        "status", "DRAFT", "version", 1, "created_at", now, "updated_at", now
                )).unwrap();
                trace.enterNode("upd", 4);
                ports.db().updateOptimistic(tx, "records", u, 1, Map.of("title", "T2", "updated_at", now)).unwrap();
                trace.enterNode("commit", 5);
                ports.db().txCommit(tx).unwrap();
            } finally {
                ports.db().txRollbackQuietly(tx);
            }

            trace.enterNode("get", 6);
            ports.db().getById(null, "records", u, false).unwrap();
            trace.enterNode("page", 7);
            ports.db().queryPage("records", Map.of(), "created_at DESC, id ASC", 0, 10).unwrap();
            trace.enterNode("fs", 8);
            FsWriteResult wr = ports.fs().writeAtomicUtf8("out.json", "{}").unwrap();
            trace.enterNode("ext", 9);
            String tag = Values.asString(ports.ext("TagLib").call("tag", List.of(wr.fileName())).unwrap());
            trace.enterNode("del", 10);
            ports.db().deleteById("records", u).unwrap();
            return tag;
        };

        ExecutionTraceBuffer liveTrace = new ExecutionTraceBuffer();
        EvidenceVector traced = TracingPorts.wrap(base, liveTrace);
        Object liveOut = multiPortArtifact.invoke(traced, liveTrace, "trigger");
        assertEquals("TAG-out.json", liveOut);

        ReplayCapsule cap = ReplayCapsuleRecorder.recordFault(
                "Multi.Flow", "h:multi", 5L, "trigger", liveTrace, DagIndex.empty(), new PrivacyScrubber("k"));
        ReplayCapsule roundTripped = ReplayCapsule.fromJson(cap.toJson());

        // Warm up RecordedPortHandler/StrictJsonCodec classes on first JVM invocation, then assert < 5 ms replay
        ReplayRunner.replay(multiPortArtifact, roundTripped, DagIndex.empty());
        ReplayRunner.ReplayResult replayed = ReplayRunner.replay(multiPortArtifact, roundTripped, DagIndex.empty());
        assertEquals("TAG-out.json", replayed.output());
        assertTrue(replayed.durationMillis() < 5.0,
                () -> "Expected < 5 ms replay, got " + replayed.durationMillis() + " ms");
    }

    @Test
    void codecValidationBranchesHttpSanitizationScrubberTypesAndMemPortFaults() throws Exception {
        // 1. Exercise all StrictJsonCodec type/range rejection branches
        SchemaDescriptor childSchema = SchemaDescriptor.of("Child", List.of(
                FieldDescriptor.str("s", true, 2, 4, "^[a-z]+$")
        ));
        SchemaDescriptor fullSchema = SchemaDescriptor.builder("Full")
                .linear(false)
                .additionalPropertiesAllowed(false)
                .field(FieldDescriptor.str("s", true, 2, 5, "^[A-Z]+$"))
                .field(FieldDescriptor.enumField("en", true, List.of("A", "B")))
                .field(FieldDescriptor.intField("i", true, 1L, 10L))
                .field(FieldDescriptor.builder("d", FieldKind.DEC)
                        .minDec(new BigDecimal("1.0"))
                        .exclusiveMinDec(BigDecimal.ZERO)
                        .maxDec(new BigDecimal("50.0"))
                        .build())
                .field(FieldDescriptor.bool("b", true))
                .field(FieldDescriptor.uuid("u", true))
                .field(FieldDescriptor.time("t", true))
                .field(FieldDescriptor.builder("raw", FieldKind.BYTES).build())
                .field(FieldDescriptor.list("arr", true, FieldDescriptor.intField("item", true, 0L, 5L)))
                .field(FieldDescriptor.record("rec", true, childSchema))
                .build();

        assertFalse(fullSchema.linear());
        assertNull(fullSchema.tableName());
        assertNotNull(fullSchema.field("s"));
        assertTrue(SchemaDescriptor.empty("Empty").fields().isEmpty());

        String badTypesJson = """
                {
                  "s": 123,
                  "en": 456,
                  "i": "notint",
                  "d": true,
                  "b": "true",
                  "u": 99,
                  "t": 88,
                  "raw": 77,
                  "arr": "notarray",
                  "rec": "notobj",
                  "extra": 1
                }
                """;
        Outcome<Map<String, Object>> bad1 = StrictJsonCodec.decodeRequiredBody(badTypesJson, fullSchema);
        assertTrue(bad1.isErr());
        assertEquals("ValidationErr", bad1.unwrapErr().variant());

        String badRangesJson = """
                {
                  "s": "TOOLONG_lowercase",
                  "en": "C",
                  "i": 99,
                  "d": 99.5,
                  "b": false,
                  "u": "bad-uuid",
                  "t": "bad-time",
                  "raw": "%%%not-base64%%%",
                  "arr": [null, -1, 9],
                  "rec": {"s": "1"}
                }
                """;
        Outcome<Map<String, Object>> bad2 = StrictJsonCodec.decodeRequiredBody(badRangesJson, fullSchema);
        assertTrue(bad2.isErr());

        assertTrue(StrictJsonCodec.decodeRequiredBody((byte[]) null, childSchema).isErr());
        assertTrue(StrictJsonCodec.decodeOptionalBody((byte[]) null, SchemaDescriptor.empty("E")).isOk());
        assertTrue(StrictJsonCodec.decodeOptionalBody("{bad".getBytes(StandardCharsets.UTF_8), SchemaDescriptor.empty("E")).isErr());
        assertEquals("v", StrictJsonCodec.readMap("{\"k\":\"v\"}").get("k"));

        // 2. StandardHttpPort parameter types & leak sanitization
        StandardHttpPort http = new StandardHttpPort("/test", FixedClockPort.utc2026());
        SchemaDescriptor pSchema = SchemaDescriptor.of("P", List.of(
                FieldDescriptor.intField("num", true, 1L, 10L),
                FieldDescriptor.enumField("kind", true, List.of("X")),
                FieldDescriptor.str("slug", true, 2, 8, "^[a-z]+$")
        ));
        SchemaDescriptor qSchema = SchemaDescriptor.of("Q", List.of(
                FieldDescriptor.dec("minAmt", true, BigDecimal.ONE, BigDecimal.ZERO),
                FieldDescriptor.bool("active", true),
                FieldDescriptor.time("since", true)
        ));
        var okBind = http.bind(
                new dev.rosetta.runtime.port.http.HttpIngress(
                        "GET", "/test",
                        Map.of("num", "5", "kind", "X", "slug", "abc"),
                        Map.of("minAmt", "2.5", "active", "true", "since", "2026-01-01T00:00:00Z"),
                        "", Map.of()),
                pSchema, qSchema, null);
        assertTrue(okBind.isOk());

        var badQueryBind = http.bind(
                new dev.rosetta.runtime.port.http.HttpIngress(
                        "GET", "/test",
                        Map.of("num", "5", "kind", "X", "slug", "abc"),
                        Map.of("minAmt", "0", "active", "true", "since", "2026-01-01T00:00:00Z"),
                        "", Map.of()),
                pSchema, qSchema, null);
        assertEquals("ValidationErr", badQueryBind.unwrapErr().variant());

        var leakedFail = http.fail(
                500, "INTERNAL_ERROR", "INTERNAL",
                "SELECT * FROM users WHERE ck_secret = 1 at java.lang.Thread.run(Thread.java:1)",
                List.of(new FieldViolation("f", "INSERT INTO secret VALUES (1)")));
        String errSerialized = StrictJsonCodec.writeString(leakedFail.withHeader("X-Test", "1").body());
        assertFalse(errSerialized.contains("SELECT"));
        assertFalse(errSerialized.contains("INSERT"));
        assertFalse(errSerialized.contains("ck_secret"));

        // LimitedInputStream byte-by-byte boundary check
        try (var lim = new dev.rosetta.runtime.port.http.LoomHttpServer.LimitedInputStream(
                new java.io.ByteArrayInputStream(new byte[]{1, 2, 3}), 2)) {
            assertEquals(1, lim.read());
            assertEquals(2, lim.read());
            assertThrows(dev.rosetta.runtime.port.http.LoomHttpServer.BodyTooLargeException.class, lim::read);
        }

        // 3. PrivacyScrubber numeric/symbol pseudonymization & DagIndex resource fallback
        PrivacyScrubber scrubber = new PrivacyScrubber("test-key");
        Map<String, Sensitivity> sens = Map.of(
                "posDec", Sensitivity.PII,
                "negDec", Sensitivity.SENSITIVE,
                "zeroDec", Sensitivity.PII,
                "posInt", Sensitivity.PII,
                "negInt", Sensitivity.PII,
                "posLong", Sensitivity.PII,
                "symbols", Sensitivity.PII,
                "digits", Sensitivity.PII
        );
        Map<String, Object> rawNums = Map.of(
                "posDec", new BigDecimal("12.34"),
                "negDec", new BigDecimal("-5.50"),
                "zeroDec", BigDecimal.ZERO,
                "posInt", 42,
                "negInt", -7,
                "posLong", 1000L,
                "symbols", "!!!",
                "digits", "987654"
        );
        @SuppressWarnings("unchecked")
        Map<String, Object> pseudoNums = (Map<String, Object>) scrubber.scrubForCapsule(rawNums, Sensitivity.NONE, sens);
        assertTrue(((BigDecimal) pseudoNums.get("posDec")).signum() > 0);
        assertNotEquals(0, ((BigDecimal) pseudoNums.get("posDec")).compareTo(new BigDecimal("12.34")));
        assertTrue(((BigDecimal) pseudoNums.get("negDec")).signum() < 0);
        assertEquals(0, ((BigDecimal) pseudoNums.get("zeroDec")).signum());
        assertTrue((Integer) pseudoNums.get("posInt") > 0 && (Integer) pseudoNums.get("posInt") != 42);
        assertTrue((Integer) pseudoNums.get("negInt") < 0 && (Integer) pseudoNums.get("negInt") != -7);
        assertTrue((Long) pseudoNums.get("posLong") > 0L);
        assertEquals("###", pseudoNums.get("symbols"));
        assertEquals(6, ((String) pseudoNums.get("digits")).length());
        assertNotEquals("987654", pseudoNums.get("digits"));

        assertTrue(DagIndex.fromResource(CoreAlgebraAndCodecTest.class.getClassLoader()).artifacts().isEmpty());
        assertEquals(64, HashPort.sha256().sha256HexUtf8("rosetta").length());
        assertNotNull(dev.rosetta.runtime.port.fs.NioFsPort.fromEnv().rootDir());

        // 4. MemDbPort tx serialization conflict, seeded RNG faults & MemFsPort controls
        MemDbPort memDb = MemDbPort.forBench01();
        UUID id = UUID.fromString("00000000-0000-4000-8000-000000000055");
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        memDb.insert(null, "records", Map.of(
                "id", id, "code", "C55", "title", "T", "amount", BigDecimal.TEN,
                "status", "DRAFT", "version", 1, "created_at", now, "updated_at", now
        )).unwrap();

        TxHandle txA = memDb.txBegin().unwrap();
        memDb.updateOptimistic(txA, "records", id, 1, Map.of("title", "TxA", "updated_at", now)).unwrap();
        // Concurrent update commits on main store before txA commits
        memDb.updateOptimistic(null, "records", id, 1, Map.of("title", "Outside", "updated_at", now)).unwrap();
        assertTrue(memDb.txCommit(txA).isErr());

        memDb.configureSeededFaults(99L, 1.0);
        assertEquals("DbIo", memDb.getById(null, "records", id, false).unwrapErr().variant());

        MemFsPort memFs = new MemFsPort();
        memFs.writeAtomicUtf8("f1.json", "ok").unwrap();
        assertTrue(memFs.listFiles().contains("f1.json"));
        memFs.setFailAllWrites(true);
        assertTrue(memFs.writeAtomicUtf8("f2.json", "fail").isErr());
        memFs.setFailAllWrites(false);
        memFs.addDirectoryObstacle("f2.json");
        memFs.removeDirectoryObstacle("f2.json");
        assertTrue(memFs.writeAtomicUtf8("f2.json", "ok").isOk());

        FixedClockPort fc = new FixedClockPort(now);
        fc.set(now.plusSeconds(10));
        assertEquals(now.plusSeconds(20), fc.advance(java.time.Duration.ofSeconds(10)));
        assertEquals(0L, new SeqUuidPort().currentSequence());
        assertNotNull(new dev.rosetta.runtime.port.mem.MemHttpPort());

        // 5. ReplayRunner catching unhandled Throwable inside artifact -> BUG_INTERNAL
        ReplayCapsule emptyCap = new ReplayCapsule(
                "0.1", "cap:00000001", "Broken.Art", "h:1", 0L, "in", List.of(), "n0", null);
        ReplayRunner.ReplayResult bugRes = ReplayRunner.replay(
                (p, tr, in) -> {
                    tr.enterNode("n0", 0);
                    throw new RuntimeException("boom");
                },
                emptyCap,
                DagIndex.empty()
        );
        assertNull(bugRes.output());
        assertEquals("BUG_INTERNAL", bugRes.diagnostic().code());
    }
}
