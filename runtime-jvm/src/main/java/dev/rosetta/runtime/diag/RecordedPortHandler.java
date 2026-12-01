package dev.rosetta.runtime.diag;

import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.ExtPort;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.auth.AuthPort;
import dev.rosetta.runtime.port.db.DbPort;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.fs.FsPort;
import dev.rosetta.runtime.port.fs.FsWriteResult;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpPort;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure in-memory port replay driver matching {@code (nodeId, port, op)} calls
 * against a {@link ReplayCapsule} log and raising {@link CapsuleDriftException}
 * immediately upon divergence.
 */
public final class RecordedPortHandler {

    public static final class CapsuleDriftException extends RuntimeException {
        private final String nodeId;
        private final Map<String, Object> causeDetails;

        public CapsuleDriftException(String nodeId, Map<String, Object> causeDetails) {
            super("CAPSULE_DRIFT at node " + nodeId, null, false, false);
            this.nodeId = nodeId;
            this.causeDetails = causeDetails;
        }

        public String nodeId() {
            return nodeId;
        }

        public Map<String, Object> causeDetails() {
            return causeDetails;
        }
    }

    private final ReplayCapsule capsule;
    private final ExecutionTraceBuffer replayTrace;
    private int cursor = 0;

    public RecordedPortHandler(ReplayCapsule capsule, ExecutionTraceBuffer replayTrace) {
        this.capsule = Objects.requireNonNull(capsule, "capsule");
        this.replayTrace = Objects.requireNonNull(replayTrace, "replayTrace");
    }

    public EvidenceVector toEvidenceVector() {
        String rawPath = capsule.ingress() instanceof HttpIngress hi ? hi.rawPath() : "/";
        ClockPort untracedHttpClock = FixedClockPort.utc2026();
        HttpPort http = new StandardHttpPort(rawPath, untracedHttpClock);
        DbPort db = new ReplayDbPort();
        FsPort fs = new ReplayFsPort();
        ClockPort clock = new ReplayClockPort();
        IdPort id = new ReplayIdPort();
        HashPort hash = HashPort.sha256();
        AuthPort auth = new ReplayAuthPort();

        Map<String, ExtPort> extPorts = new LinkedHashMap<>();
        for (ReplayCapsule.RecordedPortCall call : capsule.portLog()) {
            if (call.port().startsWith("Ext:")) {
                String extName = call.port().substring(4);
                extPorts.computeIfAbsent(extName, ReplayExtPort::new);
            } else if ("Ext".equals(call.port())) {
                extPorts.computeIfAbsent("Ext", ReplayExtPort::new);
            }
        }
        return new EvidenceVector(http, db, fs, clock, id, hash, auth, extPorts);
    }

    private Outcome<Object> nextRecordedOutcome(String actualPort, String actualOp, Object argsForHash) {
        String actualNode = replayTrace.currentNodeId();
        List<ReplayCapsule.RecordedPortCall> log = capsule.portLog();
        if (cursor >= log.size()) {
            throw new CapsuleDriftException(actualNode, Map.of(
                    "reason", "Unexpected extra port call beyond recorded capsule log",
                    "actual", List.of(actualNode, actualPort, actualOp),
                    "logSize", log.size()
            ));
        }

        ReplayCapsule.RecordedPortCall expected = log.get(cursor++);
        boolean nodeMatches = expected.nodeId().equals(actualNode);
        boolean portMatches = expected.port().equals(actualPort)
                || (expected.port().startsWith("Ext") && actualPort.startsWith("Ext"));
        boolean opMatches = expected.op().equals(actualOp);

        if (!nodeMatches || !portMatches || !opMatches) {
            throw new CapsuleDriftException(actualNode, Map.of(
                    "seq", expected.seq(),
                    "expected", List.of(expected.nodeId(), expected.port(), expected.op()),
                    "actual", List.of(actualNode, actualPort, actualOp)
            ));
        }

        Outcome<Object> out = expected.outcome().toOutcome();
        replayTrace.recordPortCallWithHash(actualNode, actualPort, actualOp, expected.argsHash(), out);
        return out;
    }

    private final class ReplayAuthPort implements AuthPort {
        @Override
        public String hashPassword(String raw) {
            Outcome<Object> out = nextRecordedOutcome("Auth", "hashPassword", List.of(PrivacyScrubber.REDACTED));
            return Values.asString(out.unwrap());
        }

        @Override
        public boolean verifyPassword(String raw, String hash) {
            Outcome<Object> out = nextRecordedOutcome("Auth", "verifyPassword",
                    List.of(PrivacyScrubber.REDACTED, PrivacyScrubber.REDACTED));
            return Values.asBool(out.unwrap());
        }

        @Override
        public String issueToken(UUID userId) {
            Outcome<Object> out = nextRecordedOutcome("Auth", "issueToken", List.of(userId.toString()));
            return Values.asString(out.unwrap());
        }

        @Override
        public Outcome<UUID> verifyToken(String token) {
            Outcome<Object> out = nextRecordedOutcome("Auth", "verifyToken", List.of(PrivacyScrubber.REDACTED));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asUuid(out.unwrap()));
        }

        @Override
        public boolean isReplay() {
            return true;
        }
    }

    private final class ReplayClockPort implements ClockPort {
        @Override
        public Instant now() {
            Outcome<Object> out = nextRecordedOutcome("Clock", "now", List.of());
            return Values.asTime(out.unwrap());
        }
    }

    private final class ReplayIdPort implements IdPort {
        @Override
        public UUID uuid() {
            Outcome<Object> out = nextRecordedOutcome("Id", "uuid", List.of());
            return Values.asUuid(out.unwrap());
        }
    }

    private final class ReplayFsPort implements FsPort {
        @Override
        public Outcome<FsWriteResult> writeAtomic(String fileName, byte[] data) {
            Outcome<Object> out = nextRecordedOutcome("Fs", "writeAtomic", List.of(fileName, data == null ? 0 : data.length));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            Object raw = out.unwrap();
            if (raw instanceof FsWriteResult res) {
                return Outcome.ok(res);
            }
            Map<String, Object> m = Values.asMap(raw);
            return Outcome.ok(new FsWriteResult(Values.asString(m.get("fileName")), Values.asInt(m.get("bytesWritten"))));
        }
    }

    private final class ReplayExtPort implements ExtPort {
        private final String name;

        private ReplayExtPort(String name) {
            this.name = name;
        }

        @Override
        public String coordinate() {
            return "replay:" + name;
        }

        @Override
        public Outcome<Opt<Object>> call(String op, List<Object> args) {
            String portTag = "Ext".equals(name) ? "Ext" : "Ext:" + name;
            Outcome<Object> out = nextRecordedOutcome(portTag, op, args);
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asOpt(out.unwrap()));
        }
    }

    private final class ReplayDbPort implements DbPort {
        @Override
        public Outcome<TxHandle> txBegin() {
            Outcome<Object> out = nextRecordedOutcome("Db", "txBegin", List.of());
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            String txId = out.unwrap() == null ? "replay-tx" : String.valueOf(out.unwrap());
            return Outcome.ok(new ReplayTxHandle(txId));
        }

        @Override
        public Outcome<Boolean> txCommit(TxHandle tx) {
            Outcome<Object> out = nextRecordedOutcome("Db", "txCommit", tx == null ? null : tx.txId());
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            if (tx != null) {
                tx.close();
            }
            return Outcome.ok(Values.asBool(out.unwrap()));
        }

        @Override
        public void txRollbackQuietly(TxHandle tx) {
            if (tx != null) {
                tx.close();
            }
        }

        @Override
        public Outcome<Map<String, Object>> insert(Object txOrNull, String table, Map<String, Object> row) {
            Outcome<Object> out = nextRecordedOutcome("Db", "insert", List.of(table, row));
            return coerceRowOutcome(out);
        }

        @Override
        public Outcome<Map<String, Object>> getById(Object txOrNull, String table, UUID id, boolean forUpdate) {
            Outcome<Object> out = nextRecordedOutcome("Db", "getById", List.of(table, id.toString(), forUpdate));
            return coerceRowOutcome(out);
        }

        @Override
        public Outcome<Map<String, Object>> getBy(Object txOrNull, String table, String column, Object value) {
            Outcome<Object> out = nextRecordedOutcome("Db", "getBy", List.of(table, column, String.valueOf(value)));
            return coerceRowOutcome(out);
        }

        @Override
        public Outcome<PageResult<Map<String, Object>>> queryPage(
                String table,
                Map<String, Object> eqFilters,
                String orderByClause,
                int page,
                int size
        ) {
            Outcome<Object> out = nextRecordedOutcome(
                    "Db", "queryPage", List.of(table, eqFilters == null ? Map.of() : eqFilters, orderByClause, page, size));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            Object val = out.unwrap();
            if (val instanceof PageResult<?> pr) {
                List<Map<String, Object>> rows = new ArrayList<>(pr.items().size());
                for (Object item : pr.items()) {
                    rows.add(rehydrateRowMap(Values.asMap(item)));
                }
                return Outcome.ok(new PageResult<>(rows, pr.page(), pr.size(), pr.totalItems(), pr.totalPages()));
            }
            Map<String, Object> m = Values.asMap(val);
            List<Object> rawItems = Values.asList(m.get("items"));
            List<Map<String, Object>> rows = new ArrayList<>(rawItems.size());
            for (Object item : rawItems) {
                rows.add(rehydrateRowMap(Values.asMap(item)));
            }
            return Outcome.ok(new PageResult<>(
                    rows,
                    Values.asInt(m.get("page")),
                    Values.asInt(m.get("size")),
                    Values.asLong(m.get("totalItems")),
                    Values.asInt(m.get("totalPages"))
            ));
        }

        @Override
        public Outcome<List<Map<String, Object>>> queryList(
                Object txOrNull,
                String table,
                Map<String, Object> eqFilters,
                String orderByClause
        ) {
            Outcome<Object> out = nextRecordedOutcome(
                    "Db", "queryList", List.of(table, eqFilters == null ? Map.of() : eqFilters, orderByClause));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            List<Object> rawItems = Values.asList(out.unwrap());
            List<Map<String, Object>> rows = new ArrayList<>(rawItems.size());
            for (Object item : rawItems) {
                rows.add(rehydrateRowMap(Values.asMap(item)));
            }
            return Outcome.ok(Collections.unmodifiableList(rows));
        }

        @Override
        public Outcome<Map<String, Object>> updateOptimistic(
                Object txOrNull,
                String table,
                UUID id,
                int expectedVersion,
                Map<String, Object> updatedColumns
        ) {
            Outcome<Object> out = nextRecordedOutcome(
                    "Db", "updateOptimistic", List.of(table, id.toString(), expectedVersion, updatedColumns));
            return coerceRowOutcome(out);
        }

        @Override
        public Outcome<Map<String, Object>> updateBy(
                Object txOrNull,
                String table,
                UUID id,
                Map<String, Object> updatedColumns
        ) {
            Outcome<Object> out = nextRecordedOutcome(
                    "Db", "updateBy", List.of(table, id.toString(), updatedColumns));
            return coerceRowOutcome(out);
        }

        @Override
        public Outcome<Boolean> deleteById(Object txOrNull, String table, UUID id) {
            Outcome<Object> out = nextRecordedOutcome("Db", "deleteById", List.of(table, id.toString()));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asBool(out.unwrap()));
        }

        @Override
        public Outcome<Integer> deleteBy(Object txOrNull, String table, Map<String, Object> eqFilters) {
            Outcome<Object> out = nextRecordedOutcome("Db", "deleteBy", List.of(table, eqFilters == null ? Map.of() : eqFilters));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asInt(out.unwrap()));
        }

        @Override
        public Outcome<Boolean> link(
                Object txOrNull,
                String joinTable,
                String leftCol,
                Object leftVal,
                String rightCol,
                Object rightVal
        ) {
            Outcome<Object> out = nextRecordedOutcome("Db", "link",
                    List.of(joinTable, leftCol, String.valueOf(leftVal), rightCol, String.valueOf(rightVal)));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asBool(out.unwrap()));
        }

        @Override
        public Outcome<Boolean> unlink(
                Object txOrNull,
                String joinTable,
                String leftCol,
                Object leftVal,
                String rightCol,
                Object rightVal
        ) {
            Outcome<Object> out = nextRecordedOutcome("Db", "unlink",
                    List.of(joinTable, leftCol, String.valueOf(leftVal), rightCol, String.valueOf(rightVal)));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asBool(out.unwrap()));
        }

        @Override
        public Outcome<Boolean> exists(Object txOrNull, String table, Map<String, Object> eqFilters) {
            Outcome<Object> out = nextRecordedOutcome("Db", "exists", List.of(table, eqFilters == null ? Map.of() : eqFilters));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asBool(out.unwrap()));
        }

        @Override
        public Outcome<Integer> count(Object txOrNull, String table, Map<String, Object> eqFilters) {
            Outcome<Object> out = nextRecordedOutcome("Db", "count", List.of(table, eqFilters == null ? Map.of() : eqFilters));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(Values.asInt(out.unwrap()));
        }

        @Override
        public Outcome<List<String>> distinctStrings(String table, String column) {
            Outcome<Object> out = nextRecordedOutcome("Db", "distinctStrings", List.of(table, column));
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            List<Object> raw = Values.asList(out.unwrap());
            List<String> strs = new ArrayList<>(raw.size());
            for (Object item : raw) {
                strs.add(Values.asString(item));
            }
            return Outcome.ok(Collections.unmodifiableList(strs));
        }

        private Outcome<Map<String, Object>> coerceRowOutcome(Outcome<Object> out) {
            if (out instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            return Outcome.ok(rehydrateRowMap(Values.asMap(out.unwrap())));
        }
    }

    private static Map<String, Object> rehydrateRowMap(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            if (v instanceof String s && (key.endsWith("_at") || key.endsWith("At"))) {
                try {
                    v = Instant.parse(s);
                } catch (DateTimeParseException ignored) {
                }
            }
            out.put(key, v);
        }
        return Collections.unmodifiableMap(out);
    }

    private static final class ReplayTxHandle implements TxHandle {
        private final String txId;
        private final AtomicBoolean completed = new AtomicBoolean(false);

        private ReplayTxHandle(String txId) {
            this.txId = txId;
        }

        @Override
        public String txId() {
            return txId;
        }

        @Override
        public boolean isCompleted() {
            return completed.get();
        }

        @Override
        public void close() {
            completed.set(true);
        }
    }
}
