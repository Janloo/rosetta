package dev.rosetta.runtime.port;

import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.port.auth.AuthPort;
import dev.rosetta.runtime.port.db.DbPort;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.fs.FsPort;
import dev.rosetta.runtime.port.fs.FsWriteResult;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Wraps capability ports in an {@link EvidenceVector} so every {@code Db}, {@code Fs},
 * {@code Auth}, {@code Clock}, {@code Id}, and {@code Ext} operation automatically records its
 * deterministic call entry into the invocation's {@link ExecutionTraceBuffer}.
 */
public final class TracingPorts {

    private TracingPorts() {
    }

    public static EvidenceVector wrap(EvidenceVector delegate, ExecutionTraceBuffer trace) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(trace, "trace");

        DbPort tracedDb = delegate.db() == null ? null : new TracingDbPort(delegate.db(), trace);
        FsPort tracedFs = delegate.fs() == null ? null : new TracingFsPort(delegate.fs(), trace);
        ClockPort tracedClock = delegate.clock() == null ? null : new TracingClockPort(delegate.clock(), trace);
        IdPort tracedId = delegate.id() == null ? null : new TracingIdPort(delegate.id(), trace);
        AuthPort tracedAuth = delegate.auth() == null ? null : new TracingAuthPort(delegate.auth(), trace);

        Map<String, ExtPort> tracedExts = new LinkedHashMap<>(delegate.extPorts().size());
        for (Map.Entry<String, ExtPort> e : delegate.extPorts().entrySet()) {
            tracedExts.put(e.getKey(), new TracingExtPort(e.getKey(), e.getValue(), trace));
        }

        return new EvidenceVector(
                delegate.http(),
                tracedDb,
                tracedFs,
                tracedClock,
                tracedId,
                delegate.hash(),
                tracedAuth,
                tracedExts
        );
    }

    private static final class TracingAuthPort implements AuthPort {
        private final AuthPort delegate;
        private final ExecutionTraceBuffer trace;

        private TracingAuthPort(AuthPort delegate, ExecutionTraceBuffer trace) {
            this.delegate = delegate;
            this.trace = trace;
        }

        @Override
        public String hashPassword(String raw) {
            String hashed = delegate.hashPassword(raw);
            trace.recordPortCall(trace.currentNodeId(), "Auth", "hashPassword",
                    List.of(PrivacyScrubber.REDACTED), Outcome.ok(PrivacyScrubber.REDACTED));
            return hashed;
        }

        @Override
        public boolean verifyPassword(String raw, String hash) {
            boolean ok = delegate.verifyPassword(raw, hash);
            trace.recordPortCall(trace.currentNodeId(), "Auth", "verifyPassword",
                    List.of(PrivacyScrubber.REDACTED, PrivacyScrubber.REDACTED), Outcome.ok(ok));
            return ok;
        }

        @Override
        public String issueToken(UUID userId) {
            String tok = delegate.issueToken(userId);
            trace.recordPortCall(trace.currentNodeId(), "Auth", "issueToken",
                    List.of(userId.toString()), Outcome.ok(PrivacyScrubber.REDACTED));
            return tok;
        }

        @Override
        public Outcome<UUID> verifyToken(String token) {
            Outcome<UUID> out = delegate.verifyToken(token);
            return trace.recordPortCall(trace.currentNodeId(), "Auth", "verifyToken",
                    List.of(PrivacyScrubber.REDACTED), out);
        }
    }

    private static final class TracingClockPort implements ClockPort {
        private final ClockPort delegate;
        private final ExecutionTraceBuffer trace;

        private TracingClockPort(ClockPort delegate, ExecutionTraceBuffer trace) {
            this.delegate = delegate;
            this.trace = trace;
        }

        @Override
        public Instant now() {
            Instant t = delegate.now();
            trace.recordPortCall(trace.currentNodeId(), "Clock", "now", List.of(), Outcome.ok(t));
            return t;
        }
    }

    private static final class TracingIdPort implements IdPort {
        private final IdPort delegate;
        private final ExecutionTraceBuffer trace;

        private TracingIdPort(IdPort delegate, ExecutionTraceBuffer trace) {
            this.delegate = delegate;
            this.trace = trace;
        }

        @Override
        public UUID uuid() {
            UUID u = delegate.uuid();
            trace.recordPortCall(trace.currentNodeId(), "Id", "uuid", List.of(), Outcome.ok(u.toString()));
            return u;
        }
    }

    private static final class TracingFsPort implements FsPort {
        private final FsPort delegate;
        private final ExecutionTraceBuffer trace;

        private TracingFsPort(FsPort delegate, ExecutionTraceBuffer trace) {
            this.delegate = delegate;
            this.trace = trace;
        }

        @Override
        public Outcome<FsWriteResult> writeAtomic(String fileName, byte[] data) {
            Outcome<FsWriteResult> out = delegate.writeAtomic(fileName, data);
            return trace.recordPortCall(
                    trace.currentNodeId(),
                    "Fs",
                    "writeAtomic",
                    List.of(String.valueOf(fileName), data == null ? 0 : data.length),
                    out
            );
        }
    }

    private static final class TracingExtPort implements ExtPort {
        private final String portKey;
        private final ExtPort delegate;
        private final ExecutionTraceBuffer trace;

        private TracingExtPort(String portKey, ExtPort delegate, ExecutionTraceBuffer trace) {
            this.portKey = "Ext".equals(portKey) ? "Ext" : "Ext:" + portKey;
            this.delegate = delegate;
            this.trace = trace;
        }

        @Override
        public String coordinate() {
            return delegate.coordinate();
        }

        @Override
        public Outcome<Opt<Object>> call(String op, List<Object> args) {
            Outcome<Opt<Object>> out = delegate.call(op, args);
            return trace.recordPortCall(trace.currentNodeId(), portKey, op, args, out);
        }
    }

    private static final class TracingDbPort implements DbPort {
        private final DbPort delegate;
        private final ExecutionTraceBuffer trace;

        private TracingDbPort(DbPort delegate, ExecutionTraceBuffer trace) {
            this.delegate = delegate;
            this.trace = trace;
        }

        @Override
        public Outcome<TxHandle> txBegin() {
            Outcome<TxHandle> out = delegate.txBegin();
            return trace.recordPortCall(trace.currentNodeId(), "Db", "txBegin", List.of(), out);
        }

        @Override
        public Outcome<Boolean> txCommit(TxHandle tx) {
            Outcome<Boolean> out = delegate.txCommit(tx);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "txCommit", tx == null ? null : tx.txId(), out);
        }

        @Override
        public void txRollbackQuietly(TxHandle tx) {
            delegate.txRollbackQuietly(tx);
        }

        @Override
        public Outcome<Map<String, Object>> insert(Object txOrNull, String table, Map<String, Object> row) {
            Outcome<Map<String, Object>> out = delegate.insert(txOrNull, table, row);
            return trace.recordPortCall(trace.currentNodeId(), "Db", "insert", List.of(table, row), out);
        }

        @Override
        public Outcome<Map<String, Object>> getById(Object txOrNull, String table, UUID id, boolean forUpdate) {
            Outcome<Map<String, Object>> out = delegate.getById(txOrNull, table, id, forUpdate);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "getById", List.of(table, id.toString(), forUpdate), out);
        }

        @Override
        public Outcome<Map<String, Object>> getBy(Object txOrNull, String table, String column, Object value) {
            Outcome<Map<String, Object>> out = delegate.getBy(txOrNull, table, column, value);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "getBy", List.of(table, column, String.valueOf(value)), out);
        }

        @Override
        public Outcome<PageResult<Map<String, Object>>> queryPage(
                String table,
                Map<String, Object> eqFilters,
                String orderByClause,
                int page,
                int size
        ) {
            Outcome<PageResult<Map<String, Object>>> out =
                    delegate.queryPage(table, eqFilters, orderByClause, page, size);
            return trace.recordPortCall(
                    trace.currentNodeId(),
                    "Db",
                    "queryPage",
                    List.of(table, eqFilters == null ? Map.of() : eqFilters, orderByClause, page, size),
                    out
            );
        }

        @Override
        public Outcome<List<Map<String, Object>>> queryList(
                Object txOrNull,
                String table,
                Map<String, Object> eqFilters,
                String orderByClause
        ) {
            Outcome<List<Map<String, Object>>> out = delegate.queryList(txOrNull, table, eqFilters, orderByClause);
            return trace.recordPortCall(
                    trace.currentNodeId(),
                    "Db",
                    "queryList",
                    List.of(table, eqFilters == null ? Map.of() : eqFilters, orderByClause),
                    out
            );
        }

        @Override
        public Outcome<Map<String, Object>> updateOptimistic(
                Object txOrNull,
                String table,
                UUID id,
                int expectedVersion,
                Map<String, Object> updatedColumns
        ) {
            Outcome<Map<String, Object>> out =
                    delegate.updateOptimistic(txOrNull, table, id, expectedVersion, updatedColumns);
            return trace.recordPortCall(
                    trace.currentNodeId(),
                    "Db",
                    "updateOptimistic",
                    List.of(table, id.toString(), expectedVersion, updatedColumns),
                    out
            );
        }

        @Override
        public Outcome<Map<String, Object>> updateBy(
                Object txOrNull,
                String table,
                UUID id,
                Map<String, Object> updatedColumns
        ) {
            Outcome<Map<String, Object>> out = delegate.updateBy(txOrNull, table, id, updatedColumns);
            return trace.recordPortCall(
                    trace.currentNodeId(),
                    "Db",
                    "updateBy",
                    List.of(table, id.toString(), updatedColumns),
                    out
            );
        }

        @Override
        public Outcome<Boolean> deleteById(Object txOrNull, String table, UUID id) {
            Outcome<Boolean> out = delegate.deleteById(txOrNull, table, id);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "deleteById", List.of(table, id.toString()), out);
        }

        @Override
        public Outcome<Integer> deleteBy(Object txOrNull, String table, Map<String, Object> eqFilters) {
            Outcome<Integer> out = delegate.deleteBy(txOrNull, table, eqFilters);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "deleteBy", List.of(table, eqFilters == null ? Map.of() : eqFilters), out);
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
            Outcome<Boolean> out = delegate.link(txOrNull, joinTable, leftCol, leftVal, rightCol, rightVal);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "link",
                    List.of(joinTable, leftCol, String.valueOf(leftVal), rightCol, String.valueOf(rightVal)), out);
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
            Outcome<Boolean> out = delegate.unlink(txOrNull, joinTable, leftCol, leftVal, rightCol, rightVal);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "unlink",
                    List.of(joinTable, leftCol, String.valueOf(leftVal), rightCol, String.valueOf(rightVal)), out);
        }

        @Override
        public Outcome<Boolean> exists(Object txOrNull, String table, Map<String, Object> eqFilters) {
            Outcome<Boolean> out = delegate.exists(txOrNull, table, eqFilters);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "exists", List.of(table, eqFilters == null ? Map.of() : eqFilters), out);
        }

        @Override
        public Outcome<Integer> count(Object txOrNull, String table, Map<String, Object> eqFilters) {
            Outcome<Integer> out = delegate.count(txOrNull, table, eqFilters);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "count", List.of(table, eqFilters == null ? Map.of() : eqFilters), out);
        }

        @Override
        public Outcome<Integer> sumInt(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
            Outcome<Integer> out = delegate.sumInt(txOrNull, table, column, eqFilters);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "sumInt", List.of(table, column, eqFilters == null ? Map.of() : eqFilters), out);
        }

        @Override
        public Outcome<java.math.BigDecimal> sumDec(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
            Outcome<java.math.BigDecimal> out = delegate.sumDec(txOrNull, table, column, eqFilters);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "sumDec", List.of(table, column, eqFilters == null ? Map.of() : eqFilters), out);
        }

        @Override
        public Outcome<Map<String, Object>> upsert(Object txOrNull, String table, String conflictColumn, Map<String, Object> row) {
            Outcome<Map<String, Object>> out = delegate.upsert(txOrNull, table, conflictColumn, row);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "upsert", List.of(table, conflictColumn, row), out);
        }

        @Override
        public Outcome<List<String>> distinctStrings(String table, String column) {
            Outcome<List<String>> out = delegate.distinctStrings(table, column);
            return trace.recordPortCall(
                    trace.currentNodeId(), "Db", "distinctStrings", List.of(table, column), out);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
