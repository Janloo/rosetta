package dev.rosetta.runtime.port.mem;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.port.db.DbFilterPredicate;
import dev.rosetta.runtime.port.db.DbPort;
import dev.rosetta.runtime.port.db.SqlIdentifiers;
import dev.rosetta.runtime.port.db.TxHandle;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Pure in-memory relational store ({@code MemDb}) supporting {@code @pk}, {@code @unique},
 * {@code CHECK} predicates, {@code @linear} transactions, atomic optimistic locking,
 * deterministic pagination, and seeded fault injection using {@link ReentrantLock}
 * (zero {@code synchronized} blocks).
 */
public final class MemDbPort implements DbPort {

    private static final AtomicLong TX_SEQ = new AtomicLong();

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, LinkedHashMap<String, Map<String, Object>>> tables = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> uniqueConstraints = new LinkedHashMap<>();
    private final Map<String, Map<String, Predicate<Map<String, Object>>>> checkConstraints = new LinkedHashMap<>();

    private SplittableRandom faultRng;
    private double faultProbability;
    private Outcome.Err<?> nextInjectedError;

    public MemDbPort() {
    }

    public MemDbPort(long seed, double faultProbability) {
        this.faultRng = new SplittableRandom(seed);
        this.faultProbability = faultProbability;
    }

    public static MemDbPort forBench01() {
        MemDbPort db = new MemDbPort();
        db.addUniqueConstraint("records", "code", "uq_records_code");
        db.addCheckConstraint("records", "ck_records_amount", row -> {
            Object amt = row.get("amount");
            return amt != null && Values.asDec(amt).compareTo(BigDecimal.ZERO) > 0;
        });
        db.addCheckConstraint("records", "ck_records_status", row -> {
            Object st = row.get("status");
            return st instanceof String s && List.of("DRAFT", "ACTIVE", "ARCHIVED").contains(s);
        });
        db.addCheckConstraint("records", "ck_records_ver", row -> {
            Object ver = row.get("version");
            return ver != null && Values.asInt(ver) >= 1;
        });
        return db;
    }

    public void addUniqueConstraint(String table, String column, String constraintName) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        SqlIdentifiers.requireValidIdentifier(column, "column");
        lock.lock();
        try {
            uniqueConstraints
                    .computeIfAbsent(table, k -> new LinkedHashMap<>())
                    .put(column, constraintName.toLowerCase(Locale.ROOT));
        } finally {
            lock.unlock();
        }
    }

    public void addCheckConstraint(String table, String constraintName, Predicate<Map<String, Object>> predicate) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(predicate, "predicate");
        lock.lock();
        try {
            checkConstraints
                    .computeIfAbsent(table, k -> new LinkedHashMap<>())
                    .put(constraintName.toLowerCase(Locale.ROOT), predicate);
        } finally {
            lock.unlock();
        }
    }

    public void injectNextFault(Outcome.Err<?> error) {
        lock.lock();
        try {
            this.nextInjectedError = error;
        } finally {
            lock.unlock();
        }
    }

    public void configureSeededFaults(long seed, double probability) {
        lock.lock();
        try {
            this.faultRng = new SplittableRandom(seed);
            this.faultProbability = probability;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<TxHandle> txBegin() {
        lock.lock();
        try {
            Outcome.Err<TxHandle> fault = pollFault("");
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> snapshot = deepCopyTables(tables);
            Map<String, Map<String, Integer>> baseVersions = captureVersions(tables);
            return Outcome.ok(new MemTxHandle("mem-tx-" + TX_SEQ.incrementAndGet(), snapshot, baseVersions));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Boolean> txCommit(TxHandle tx) {
        if (!(tx instanceof MemTxHandle memTx)) {
            throw new IllegalArgumentException("Incompatible TxHandle for MemDbPort: " + tx);
        }
        if (!memTx.markCompleted()) {
            return Outcome.err("DbIo", Map.of("sqlstate", "25P01", "msg", "Transaction already completed"));
        }
        lock.lock();
        try {
            Outcome.Err<Boolean> fault = pollFault("");
            if (fault != null) {
                return fault;
            }
            for (String table : memTx.touchedTables) {
                LinkedHashMap<String, Map<String, Object>> liveRows = tables.getOrDefault(table, new LinkedHashMap<>());
                Map<String, Integer> snapVers = memTx.baseVersions.getOrDefault(table, Map.of());
                for (String touchedId : memTx.touchedRowIds.getOrDefault(table, List.of())) {
                    Integer baseVer = snapVers.get(touchedId);
                    Map<String, Object> liveRow = liveRows.get(touchedId);
                    Object rawLiveVer = liveRow == null ? null : liveRow.get("version");
                    Integer liveVer = rawLiveVer == null ? null : Values.asInt(rawLiveVer);
                    if (!Objects.equals(baseVer, liveVer)) {
                        return Outcome.err(
                                "DbIo",
                                Map.of("sqlstate", "40001", "msg", "Concurrent transaction serialization conflict"),
                                Map.of("port", "Db", "sql", "40001", "table", table, "retryable", true)
                        );
                    }
                }
            }
            tables.clear();
            tables.putAll(deepCopyTables(memTx.workingTables));
            return Outcome.ok(Boolean.TRUE);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void txRollbackQuietly(TxHandle tx) {
        if (tx instanceof MemTxHandle memTx) {
            memTx.markCompleted();
        }
    }

    @Override
    public Outcome<Map<String, Object>> insert(Object txOrNull, String table, Map<String, Object> row) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(row, "row");
        lock.lock();
        try {
            Outcome.Err<Map<String, Object>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, Object> normalized = normalizeRow(row);
            String id = extractIdString(normalized);
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap =
                    targetStore.computeIfAbsent(table, k -> new LinkedHashMap<>());

            if (tableMap.containsKey(id)) {
                return Outcome.err(
                        "Unique",
                        Map.of("constraint", "pk_" + table, "field", "id"),
                        Map.of("port", "Db", "sql", "23505", "constraint", "pk_" + table, "table", table, "field", "id")
                );
            }

            Outcome.Err<Map<String, Object>> constraintErr = checkUniqueAndPredicates(table, id, normalized, tableMap);
            if (constraintErr != null) {
                return constraintErr;
            }

            tableMap.put(id, normalized);
            recordTouch(txOrNull, table, id);
            return Outcome.ok(normalized);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Map<String, Object>> getById(Object txOrNull, String table, UUID id, boolean forUpdate) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(id, "id");
        lock.lock();
        try {
            Outcome.Err<Map<String, Object>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            String idStr = id.toString();
            Map<String, Object> row = tableMap == null ? null : tableMap.get(idStr);
            if (row == null) {
                return notFound(table, id);
            }
            return Outcome.ok(row);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Map<String, Object>> getBy(Object txOrNull, String table, String column, Object value) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column").toLowerCase(Locale.ROOT);
        Object expected = normalizeValue(value);
        lock.lock();
        try {
            Outcome.Err<Map<String, Object>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            if (expected == null) {
                return Outcome.err("NotFound", Map.of(col, "null"), Map.of("port", "Db", "table", table, "column", col));
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap != null) {
                for (Map<String, Object> row : tableMap.values()) {
                    if (Values.eq(row.get(col), expected)) {
                        return Outcome.ok(row);
                    }
                }
            }
            return Outcome.err("NotFound", Map.of(col, String.valueOf(expected)), Map.of("port", "Db", "table", table, "column", col));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<PageResult<Map<String, Object>>> queryPage(
            String table,
            Map<String, Object> eqFilters,
            String orderByClause,
            int page,
            int size
    ) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        if (page < 0 || size < 1) {
            throw new IllegalArgumentException("Invalid pagination bounds");
        }
        List<SqlIdentifiers.OrderSpec> orderSpecs = SqlIdentifiers.parseOrderBy(orderByClause);

        lock.lock();
        try {
            Outcome.Err<PageResult<Map<String, Object>>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            LinkedHashMap<String, Map<String, Object>> tableMap = tables.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(new PageResult<>(List.of(), page, size, 0L, 0));
            }

            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : tableMap.values()) {
                if (matchesFilters(row, eqFilters, tables)) {
                    matched.add(row);
                }
            }

            matched.sort(buildComparator(orderSpecs));
            long totalItems = matched.size();
            int totalPages = PageResult.computeTotalPages(totalItems, size);
            int from = (int) Math.min((long) page * size, totalItems);
            int to = (int) Math.min((long) from + size, totalItems);
            List<Map<String, Object>> slice = from < to ? matched.subList(from, to) : List.of();
            return Outcome.ok(new PageResult<>(slice, page, size, totalItems, totalPages));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<List<Map<String, Object>>> queryList(
            Object txOrNull,
            String table,
            Map<String, Object> eqFilters,
            String orderByClause
    ) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        List<SqlIdentifiers.OrderSpec> orderSpecs = SqlIdentifiers.parseOrderBy(orderByClause);
        lock.lock();
        try {
            Outcome.Err<List<Map<String, Object>>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(List.of());
            }
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : tableMap.values()) {
                if (matchesFilters(row, eqFilters, targetStore)) {
                    matched.add(row);
                }
            }
            matched.sort(buildComparator(orderSpecs));
            return Outcome.ok(Collections.unmodifiableList(matched));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Map<String, Object>> updateOptimistic(
            Object txOrNull,
            String table,
            UUID id,
            int expectedVersion,
            Map<String, Object> updatedColumns
    ) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(updatedColumns, "updatedColumns");
        lock.lock();
        try {
            Outcome.Err<Map<String, Object>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            String idStr = id.toString();
            Map<String, Object> existing = tableMap == null ? null : tableMap.get(idStr);
            if (existing == null) {
                return notFound(table, id);
            }

            int actualVer = Values.asInt(existing.get("version"));
            if (actualVer != expectedVersion) {
                return Outcome.err(
                        "VersionConflict",
                        Map.of("expected", expectedVersion, "actual", actualVer),
                        Map.of(
                                "port", "Db",
                                "table", table,
                                "id", idStr,
                                "expected_ver", expectedVersion,
                                "actual_ver", actualVer
                        )
                );
            }

            Map<String, Object> merged = new LinkedHashMap<>(existing);
            for (Map.Entry<String, Object> e : updatedColumns.entrySet()) {
                String col = SqlIdentifiers.requireValidIdentifier(e.getKey(), "column");
                if (!"id".equals(col) && !"version".equals(col)) {
                    merged.put(col, normalizeValue(e.getValue()));
                }
            }
            merged.put("version", actualVer + 1);
            Map<String, Object> frozen = Collections.unmodifiableMap(merged);

            Outcome.Err<Map<String, Object>> constraintErr = checkUniqueAndPredicates(table, idStr, frozen, tableMap);
            if (constraintErr != null) {
                return constraintErr;
            }

            tableMap.put(idStr, frozen);
            recordTouch(txOrNull, table, idStr);
            return Outcome.ok(frozen);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Map<String, Object>> updateBy(
            Object txOrNull,
            String table,
            UUID id,
            Map<String, Object> updatedColumns
    ) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(updatedColumns, "updatedColumns");
        lock.lock();
        try {
            Outcome.Err<Map<String, Object>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            String idStr = id.toString().toLowerCase(Locale.ROOT);
            Map<String, Object> existing = tableMap == null ? null : tableMap.get(idStr);
            if (existing == null) {
                return notFound(table, id);
            }
            Map<String, Object> merged = new LinkedHashMap<>(existing);
            for (Map.Entry<String, Object> e : updatedColumns.entrySet()) {
                String col = SqlIdentifiers.requireValidIdentifier(e.getKey(), "column").toLowerCase(Locale.ROOT);
                if (!"id".equals(col)) {
                    merged.put(col, normalizeValue(e.getValue()));
                }
            }
            Map<String, Object> frozen = Collections.unmodifiableMap(merged);
            Outcome.Err<Map<String, Object>> constraintErr = checkUniqueAndPredicates(table, idStr, frozen, tableMap);
            if (constraintErr != null) {
                return constraintErr;
            }
            tableMap.put(idStr, frozen);
            recordTouch(txOrNull, table, idStr);
            return Outcome.ok(frozen);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Boolean> deleteById(Object txOrNull, String table, UUID id) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(id, "id");
        lock.lock();
        try {
            Outcome.Err<Boolean> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            String idStr = id.toString().toLowerCase(Locale.ROOT);
            if (tableMap == null || tableMap.remove(idStr) == null) {
                return notFound(table, id);
            }
            recordTouch(txOrNull, table, idStr);
            return Outcome.ok(Boolean.TRUE);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Integer> deleteBy(Object txOrNull, String table, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        lock.lock();
        try {
            Outcome.Err<Integer> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(0);
            }
            int removed = 0;
            Iterator<Map.Entry<String, Map<String, Object>>> it = tableMap.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Map<String, Object>> e = it.next();
                if (matchesFilters(e.getValue(), eqFilters, targetStore)) {
                    recordTouch(txOrNull, table, e.getKey());
                    it.remove();
                    removed++;
                }
            }
            return Outcome.ok(removed);
        } finally {
            lock.unlock();
        }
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
        SqlIdentifiers.requireValidIdentifier(joinTable, "joinTable");
        String lCol = SqlIdentifiers.requireValidIdentifier(leftCol, "leftCol").toLowerCase(Locale.ROOT);
        String rCol = SqlIdentifiers.requireValidIdentifier(rightCol, "rightCol").toLowerCase(Locale.ROOT);
        Object lv = normalizeValue(leftVal);
        Object rv = normalizeValue(rightVal);
        lock.lock();
        try {
            Outcome.Err<Boolean> fault = pollFault(joinTable);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap =
                    targetStore.computeIfAbsent(joinTable, k -> new LinkedHashMap<>());
            for (Map<String, Object> row : tableMap.values()) {
                if (Values.eq(row.get(lCol), lv) && Values.eq(row.get(rCol), rv)) {
                    return Outcome.ok(Boolean.FALSE);
                }
            }
            String linkId = UUID.nameUUIDFromBytes((joinTable + ":" + lv + ":" + rv).getBytes(StandardCharsets.UTF_8))
                    .toString().toLowerCase(Locale.ROOT);
            Map<String, Object> row = new LinkedHashMap<>(4);
            row.put("id", linkId);
            row.put(lCol, lv);
            row.put(rCol, rv);
            row.put("created_at", Instant.now());
            tableMap.put(linkId, Collections.unmodifiableMap(row));
            recordTouch(txOrNull, joinTable, linkId);
            return Outcome.ok(Boolean.TRUE);
        } finally {
            lock.unlock();
        }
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
        SqlIdentifiers.requireValidIdentifier(joinTable, "joinTable");
        String lCol = SqlIdentifiers.requireValidIdentifier(leftCol, "leftCol").toLowerCase(Locale.ROOT);
        String rCol = SqlIdentifiers.requireValidIdentifier(rightCol, "rightCol").toLowerCase(Locale.ROOT);
        Object lv = normalizeValue(leftVal);
        Object rv = normalizeValue(rightVal);
        lock.lock();
        try {
            Outcome.Err<Boolean> fault = pollFault(joinTable);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(joinTable);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(Boolean.FALSE);
            }
            boolean removed = false;
            Iterator<Map.Entry<String, Map<String, Object>>> it = tableMap.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Map<String, Object>> e = it.next();
                if (Values.eq(e.getValue().get(lCol), lv) && Values.eq(e.getValue().get(rCol), rv)) {
                    recordTouch(txOrNull, joinTable, e.getKey());
                    it.remove();
                    removed = true;
                }
            }
            return Outcome.ok(removed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Boolean> exists(Object txOrNull, String table, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        if (eqFilters != null) {
            for (Object v : eqFilters.values()) {
                if (v == null || v instanceof Opt.None<?>) {
                    return Outcome.ok(Boolean.FALSE);
                }
            }
        }
        lock.lock();
        try {
            Outcome.Err<Boolean> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(Boolean.FALSE);
            }
            for (Map<String, Object> row : tableMap.values()) {
                if (matchesFilters(row, eqFilters, targetStore)) {
                    return Outcome.ok(Boolean.TRUE);
                }
            }
            return Outcome.ok(Boolean.FALSE);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Integer> count(Object txOrNull, String table, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        lock.lock();
        try {
            Outcome.Err<Integer> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(0);
            }
            int cnt = 0;
            for (Map<String, Object> row : tableMap.values()) {
                if (matchesFilters(row, eqFilters, targetStore)) {
                    cnt++;
                }
            }
            return Outcome.ok(cnt);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<Integer> sumInt(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column");
        lock.lock();
        try {
            Outcome.Err<Integer> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(0);
            }
            int total = 0;
            for (Map<String, Object> row : tableMap.values()) {
                if (matchesFilters(row, eqFilters, targetStore)) {
                    Object v = row.get(col);
                    if (v instanceof Number n) {
                        total += n.intValue();
                    }
                }
            }
            return Outcome.ok(total);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<java.math.BigDecimal> sumDec(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column");
        lock.lock();
        try {
            Outcome.Err<java.math.BigDecimal> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            Map<String, LinkedHashMap<String, Map<String, Object>>> targetStore = selectStore(txOrNull);
            LinkedHashMap<String, Map<String, Object>> tableMap = targetStore.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(java.math.BigDecimal.ZERO);
            }
            java.math.BigDecimal total = java.math.BigDecimal.ZERO;
            for (Map<String, Object> row : tableMap.values()) {
                if (matchesFilters(row, eqFilters, targetStore)) {
                    Object v = row.get(col);
                    if (v instanceof java.math.BigDecimal bd) {
                        total = total.add(bd);
                    } else if (v instanceof Number n) {
                        total = total.add(java.math.BigDecimal.valueOf(n.doubleValue()));
                    }
                }
            }
            return Outcome.ok(total);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Outcome<List<String>> distinctStrings(String table, String column) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column").toLowerCase(Locale.ROOT);
        lock.lock();
        try {
            Outcome.Err<List<String>> fault = pollFault(table);
            if (fault != null) {
                return fault;
            }
            LinkedHashMap<String, Map<String, Object>> tableMap = tables.get(table);
            if (tableMap == null || tableMap.isEmpty()) {
                return Outcome.ok(List.of());
            }
            TreeSet<String> sorted = new TreeSet<>();
            for (Map<String, Object> row : tableMap.values()) {
                Object val = row.get(col);
                if (val instanceof List<?> list) {
                    for (Object elem : list) {
                        if (elem != null && !elem.toString().isBlank()) {
                            sorted.add(elem.toString());
                        }
                    }
                } else if (val instanceof String s && !s.isBlank()) {
                    String trimmed = s.trim();
                    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                        try {
                            JsonNode node = StrictJsonCodec.readTree(trimmed);
                            if (node != null && node.isArray()) {
                                for (JsonNode el : node) {
                                    if (el != null && el.isTextual() && !el.textValue().isBlank()) {
                                        sorted.add(el.textValue());
                                    }
                                }
                                continue;
                            }
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                    sorted.add(trimmed);
                }
            }
            return Outcome.ok(List.copyOf(sorted));
        } finally {
            lock.unlock();
        }
    }

    private <T> Outcome.Err<T> checkUniqueAndPredicates(
            String table,
            String currentId,
            Map<String, Object> candidateRow,
            LinkedHashMap<String, Map<String, Object>> tableMap
    ) {
        Map<String, String> uqs = uniqueConstraints.getOrDefault(table, Map.of());
        for (Map.Entry<String, String> uq : uqs.entrySet()) {
            String col = uq.getKey();
            String constraint = uq.getValue();
            Object candidateVal = candidateRow.get(col);
            if (candidateVal == null) {
                continue;
            }
            for (Map.Entry<String, Map<String, Object>> entry : tableMap.entrySet()) {
                if (entry.getKey().equals(currentId)) {
                    continue;
                }
                if (Values.eq(candidateVal, entry.getValue().get(col))) {
                    return Outcome.err(
                            "Unique",
                            Map.of("constraint", constraint, "field", col),
                            Map.of("port", "Db", "sql", "23505", "constraint", constraint, "table", table, "field", col)
                    );
                }
            }
        }

        Map<String, Predicate<Map<String, Object>>> checks = checkConstraints.getOrDefault(table, Map.of());
        for (Map.Entry<String, Predicate<Map<String, Object>>> ck : checks.entrySet()) {
            if (!ck.getValue().test(candidateRow)) {
                String constraint = ck.getKey();
                return Outcome.err(
                        "Check",
                        Map.of("constraint", constraint),
                        Map.of("port", "Db", "sql", "23514", "ck", constraint, "constraint", constraint, "table", table)
                );
            }
        }
        return null;
    }

    private <T> Outcome.Err<T> pollFault(String table) {
        if (nextInjectedError != null) {
            Outcome.Err<?> err = nextInjectedError;
            nextInjectedError = null;
            return err.retype();
        }
        if (faultRng != null && faultProbability > 0.0 && faultRng.nextDouble() < faultProbability) {
            return Outcome.err(
                    "DbIo",
                    Map.of("sqlstate", "08006", "msg", "Seeded simulated database connectivity fault"),
                    Map.of("port", "Db", "sql", "08006", "table", table, "retryable", true)
            );
        }
        return null;
    }

    private Map<String, LinkedHashMap<String, Map<String, Object>>> selectStore(Object txOrNull) {
        Object u = unwrapOpt(txOrNull);
        if (u == null) {
            return tables;
        }
        if (u instanceof MemTxHandle memTx) {
            if (memTx.isCompleted()) {
                throw new IllegalStateException("MemTxHandle already completed");
            }
            return memTx.workingTables;
        }
        throw new IllegalArgumentException("Incompatible TxHandle for MemDbPort: " + u);
    }

    private static void recordTouch(Object txOrNull, String table, String id) {
        Object u = unwrapOpt(txOrNull);
        if (u instanceof MemTxHandle memTx) {
            memTx.touchedTables.add(table);
            memTx.touchedRowIds.computeIfAbsent(table, k -> new ArrayList<>()).add(id);
        }
    }

    private static boolean matchesFilters(
            Map<String, Object> row,
            Map<String, Object> eqFilters,
            Map<String, LinkedHashMap<String, Map<String, Object>>> store
    ) {
        if (eqFilters == null || eqFilters.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, Object> e : eqFilters.entrySet()) {
            String col = SqlIdentifiers.requireValidIdentifier(e.getKey(), "filter column").toLowerCase(Locale.ROOT);
            Object expected = normalizeValue(e.getValue());
            if (expected == null) {
                continue;
            }
            if (expected instanceof DbFilterPredicate pred) {
                if (!matchesPredicate(row.get(col), pred, store)) {
                    return false;
                }
            } else if (!Values.eq(row.get(col), expected)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesPredicate(
            Object actualVal,
            DbFilterPredicate pred,
            Map<String, LinkedHashMap<String, Map<String, Object>>> store
    ) {
        return switch (pred) {
            case DbFilterPredicate.ContainsTag ct -> rowContainsTag(actualVal, ct.tag());
            case DbFilterPredicate.FavoritedByUsername fb -> {
                if (actualVal == null) {
                    yield false;
                }
                String targetUserId = null;
                LinkedHashMap<String, Map<String, Object>> users = store.get("users");
                if (users != null) {
                    for (Map<String, Object> u : users.values()) {
                        if (Values.eq(u.get("username"), fb.username())) {
                            targetUserId = String.valueOf(u.get("id")).toLowerCase(Locale.ROOT);
                            break;
                        }
                    }
                }
                if (targetUserId == null) {
                    yield false;
                }
                String artId = actualVal.toString().toLowerCase(Locale.ROOT);
                LinkedHashMap<String, Map<String, Object>> favs = store.get("favorites");
                if (favs == null) {
                    yield false;
                }
                for (Map<String, Object> f : favs.values()) {
                    if (Values.eq(f.get("user_id"), targetUserId) && Values.eq(f.get("article_id"), artId)) {
                        yield true;
                    }
                }
                yield false;
            }
            case DbFilterPredicate.FollowedByUser fl -> {
                if (actualVal == null) {
                    yield false;
                }
                String followerStr = fl.followerId().toString().toLowerCase(Locale.ROOT);
                String authorStr = actualVal.toString().toLowerCase(Locale.ROOT);
                LinkedHashMap<String, Map<String, Object>> follows = store.get("follows");
                if (follows == null) {
                    yield false;
                }
                Set<String> followed = new HashSet<>();
                for (Map<String, Object> f : follows.values()) {
                    if (Values.eq(f.get("follower_id"), followerStr) && f.get("followed_id") != null) {
                        followed.add(f.get("followed_id").toString().toLowerCase(Locale.ROOT));
                    }
                }
                yield followed.contains(authorStr);
            }
        };
    }

    private static boolean rowContainsTag(Object actualVal, String tag) {
        if (actualVal instanceof List<?> list) {
            for (Object item : list) {
                if (tag.equals(String.valueOf(item))) {
                    return true;
                }
            }
            return false;
        }
        if (actualVal instanceof String s && s.trim().startsWith("[")) {
            try {
                JsonNode node = StrictJsonCodec.readTree(s);
                if (node != null && node.isArray()) {
                    for (JsonNode el : node) {
                        if (el != null && tag.equals(el.textValue())) {
                            return true;
                        }
                    }
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return false;
    }

    private static Comparator<Map<String, Object>> buildComparator(List<SqlIdentifiers.OrderSpec> specs) {
        return (a, b) -> {
            for (SqlIdentifiers.OrderSpec spec : specs) {
                Object va = a.get(spec.column());
                Object vb = b.get(spec.column());
                int cmp = compareValues(va, vb);
                if (cmp != 0) {
                    return spec.ascending() ? cmp : -cmp;
                }
            }
            return 0;
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareValues(Object a, Object b) {
        if (a == b) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        if (a instanceof BigDecimal da && b instanceof BigDecimal db) {
            return da.compareTo(db);
        }
        if (a instanceof Instant ia && b instanceof Instant ib) {
            return ia.compareTo(ib);
        }
        if (a instanceof Number na && b instanceof Number nb) {
            return Long.compare(na.longValue(), nb.longValue());
        }
        if (a instanceof Comparable ca && a.getClass().equals(b.getClass())) {
            return ca.compareTo(b);
        }
        return a.toString().compareTo(b.toString());
    }

    private static Map<String, Object> normalizeRow(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String col = SqlIdentifiers.requireValidIdentifier(e.getKey().toLowerCase(Locale.ROOT), "column");
            out.put(col, normalizeValue(e.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object normalizeValue(Object v) {
        Object u = unwrapOpt(v);
        if (u instanceof UUID id) {
            return id.toString().toLowerCase(Locale.ROOT);
        }
        return u;
    }

    private static String extractIdString(Map<String, Object> row) {
        Object id = row.get("id");
        if (id == null) {
            throw new IllegalArgumentException("Row must include 'id' primary key");
        }
        return id.toString().toLowerCase(Locale.ROOT);
    }

    private static Object unwrapOpt(Object v) {
        if (v instanceof Opt.Some<?> s) {
            return s.value();
        }
        if (v instanceof Opt.None<?>) {
            return null;
        }
        return v;
    }

    private static <T> Outcome.Err<T> notFound(String table, UUID id) {
        return Outcome.err(
                "NotFound",
                Map.of("id", id.toString()),
                Map.of("port", "Db", "table", table, "id", id.toString())
        );
    }

    private static Map<String, LinkedHashMap<String, Map<String, Object>>> deepCopyTables(
            Map<String, LinkedHashMap<String, Map<String, Object>>> source
    ) {
        Map<String, LinkedHashMap<String, Map<String, Object>>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, LinkedHashMap<String, Map<String, Object>>> e : source.entrySet()) {
            copy.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        return copy;
    }

    private static Map<String, Map<String, Integer>> captureVersions(
            Map<String, LinkedHashMap<String, Map<String, Object>>> source
    ) {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, LinkedHashMap<String, Map<String, Object>>> e : source.entrySet()) {
            Map<String, Integer> vers = new LinkedHashMap<>(e.getValue().size());
            for (Map.Entry<String, Map<String, Object>> r : e.getValue().entrySet()) {
                Object ver = r.getValue().get("version");
                if (ver != null) {
                    vers.put(r.getKey(), Values.asInt(ver));
                }
            }
            out.put(e.getKey(), vers);
        }
        return out;
    }

    private static final class MemTxHandle implements TxHandle {
        private final String txId;
        private final Map<String, LinkedHashMap<String, Map<String, Object>>> workingTables;
        private final Map<String, Map<String, Integer>> baseVersions;
        private final List<String> touchedTables = new ArrayList<>();
        private final Map<String, List<String>> touchedRowIds = new LinkedHashMap<>();
        private final AtomicBoolean completed = new AtomicBoolean(false);

        private MemTxHandle(
                String txId,
                Map<String, LinkedHashMap<String, Map<String, Object>>> workingTables,
                Map<String, Map<String, Integer>> baseVersions
        ) {
            this.txId = txId;
            this.workingTables = workingTables;
            this.baseVersions = baseVersions;
        }

        @Override
        public String txId() {
            return txId;
        }

        @Override
        public boolean isCompleted() {
            return completed.get();
        }

        boolean markCompleted() {
            return completed.compareAndSet(false, true);
        }

        @Override
        public void close() {
            markCompleted();
        }
    }
}
