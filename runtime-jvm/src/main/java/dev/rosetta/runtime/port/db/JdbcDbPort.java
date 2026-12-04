package dev.rosetta.runtime.port.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.StrictJsonCodec;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Production JDBC implementation of {@link DbPort} backed by {@link HikariDataSource}.
 * Uses 100% parameterized {@link PreparedStatement}s, {@code READ_COMMITTED} transactions,
 * atomic optimistic locking, and zero {@code synchronized} blocks (Virtual Thread safe).
 */
public final class JdbcDbPort implements DbPort {

    public static final String ENV_DB_URL = "ROSETTA_DB_URL";
    public static final String ENV_DB_USER = "ROSETTA_DB_USER";
    public static final String ENV_DB_PASSWORD = "ROSETTA_DB_PASSWORD";
    public static final String LEGACY_ENV_DB_URL = "BENCH01_DB_URL";
    public static final String LEGACY_ENV_DB_USER = "BENCH01_DB_USER";
    public static final String LEGACY_ENV_DB_PASSWORD = "BENCH01_DB_PASSWORD";

    private static final String DEFAULT_H2_URL =
            "jdbc:h2:mem:rosetta;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1";

    private static final AtomicLong TX_COUNTER = new AtomicLong();

    private final DataSource dataSource;
    private final HikariDataSource ownedPool;

    public JdbcDbPort(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.ownedPool = dataSource instanceof HikariDataSource hk ? hk : null;
    }

    private JdbcDbPort(HikariDataSource ownedPool) {
        this.dataSource = ownedPool;
        this.ownedPool = ownedPool;
    }

    public static JdbcDbPort create(String jdbcUrl, String username, String password, String ddlSql) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(Objects.requireNonNull(jdbcUrl, "jdbcUrl"));
        if (username != null) {
            cfg.setUsername(username);
        }
        if (password != null) {
            cfg.setPassword(password);
        }
        cfg.setMaximumPoolSize(20);
        cfg.setMinimumIdle(2);
        cfg.setConnectionTimeout(10_000L);
        cfg.setPoolName("rosetta-jdbc-pool");
        HikariDataSource ds = new HikariDataSource(cfg);
        if (ddlSql != null && !ddlSql.isBlank()) {
            SchemaMigrator.migrate(ds, ddlSql);
        }
        return new JdbcDbPort(ds);
    }

    public static JdbcDbPort fromEnv(String ddlSql) {
        String url = envOrFallback(ENV_DB_URL, LEGACY_ENV_DB_URL, DEFAULT_H2_URL);
        String user = envOrFallback(ENV_DB_USER, LEGACY_ENV_DB_USER, "sa");
        String pass = System.getenv(ENV_DB_PASSWORD);
        if (pass == null) {
            pass = System.getenv(LEGACY_ENV_DB_PASSWORD);
        }
        return create(url, user, pass != null ? pass : "", ddlSql);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    @Override
    public Outcome<TxHandle> txBegin() {
        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            conn.setAutoCommit(false);
            conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            String id = "tx-" + TX_COUNTER.incrementAndGet();
            return Outcome.ok(new JdbcTxHandle(id, conn));
        } catch (SQLException ex) {
            closeQuietly(conn);
            return DbErrorMapper.map(ex, "");
        }
    }

    @Override
    public Outcome<Boolean> txCommit(TxHandle tx) {
        JdbcTxHandle jdbcTx = requireJdbcTx(tx);
        if (!jdbcTx.markCompleted()) {
            return Outcome.err("DbIo", Map.of("sqlstate", "25P01", "msg", "Transaction already completed"));
        }
        Connection conn = jdbcTx.connection();
        try {
            conn.commit();
            return Outcome.ok(Boolean.TRUE);
        } catch (SQLException ex) {
            rollbackSilent(conn);
            return DbErrorMapper.map(ex, "");
        } finally {
            restoreAndClose(conn);
        }
    }

    @Override
    public void txRollbackQuietly(TxHandle tx) {
        if (!(tx instanceof JdbcTxHandle jdbcTx)) {
            return;
        }
        if (!jdbcTx.markCompleted()) {
            return;
        }
        Connection conn = jdbcTx.connection();
        rollbackSilent(conn);
        restoreAndClose(conn);
    }

    @Override
    public Outcome<Map<String, Object>> insert(Object txOrNull, String table, Map<String, Object> row) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(row, "row");
        if (row.isEmpty()) {
            throw new IllegalArgumentException("Cannot insert empty row");
        }

        List<String> cols = new ArrayList<>(row.size());
        List<Object> vals = new ArrayList<>(row.size());
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String col = SqlIdentifiers.requireValidIdentifier(entry.getKey(), "column");
            cols.add(col);
            vals.add(entry.getValue());
        }

        StringBuilder sql = new StringBuilder("INSERT INTO ").append(SqlIdentifiers.quote(table, "table")).append(" (");
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sql.append(", ");
                placeholders.append(", ");
            }
            sql.append(SqlIdentifiers.quote(cols.get(i), "column"));
            placeholders.append('?');
        }
        sql.append(") VALUES (").append(placeholders).append(')');

        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < vals.size(); i++) {
                    bindParam(ps, i + 1, vals.get(i));
                }
                ps.executeUpdate();
            }
            Object idVal = unwrapOpt(row.get("id"));
            if (idVal != null) {
                Map<String, Object> persisted = selectSingleById(conn, table, idVal.toString(), false);
                if (persisted != null) {
                    return Outcome.ok(persisted);
                }
            }
            return Outcome.ok(normalizeMemoryMap(row));
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Map<String, Object>> getById(Object txOrNull, String table, UUID id, boolean forUpdate) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(id, "id");
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            Map<String, Object> found = selectSingleById(conn, table, id.toString(), forUpdate && activeTx != null);
            if (found == null) {
                return notFound(table, id);
            }
            return Outcome.ok(found);
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Map<String, Object>> getBy(Object txOrNull, String table, String column, Object value) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column");
        Object unwrapped = unwrapOpt(value);
        if (unwrapped == null) {
            return notFoundBy(table, col, "null");
        }
        String sql = "SELECT * FROM " + SqlIdentifiers.quote(table, "table") + " WHERE " + SqlIdentifiers.quote(col, "column") + " = ?";
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindParam(ps, 1, unwrapped);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return notFoundBy(table, col, String.valueOf(unwrapped));
                    }
                    return Outcome.ok(readRow(rs));
                }
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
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
        if (page < 0) {
            throw new IllegalArgumentException("page must be >= 0");
        }
        if (size < 1) {
            throw new IllegalArgumentException("size must be >= 1");
        }
        String orderSql = SqlIdentifiers.formatOrderBySql(orderByClause);

        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);

        String qTable = SqlIdentifiers.quote(table, "table");
        String countSql = "SELECT COUNT(*) FROM " + qTable + where;
        String pageSql = "SELECT * FROM " + qTable + where + " ORDER BY " + orderSql + " LIMIT ? OFFSET ?";

        try (Connection conn = dataSource.getConnection()) {
            long totalItems;
            try (PreparedStatement cps = conn.prepareStatement(countSql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(cps, i + 1, filterVals.get(i));
                }
                try (ResultSet rs = cps.executeQuery()) {
                    totalItems = rs.next() ? rs.getLong(1) : 0L;
                }
            }

            int totalPages = PageResult.computeTotalPages(totalItems, size);
            List<Map<String, Object>> items = new ArrayList<>();
            if (totalItems > 0 && (long) page * size < totalItems) {
                try (PreparedStatement qps = conn.prepareStatement(pageSql)) {
                    int idx = 1;
                    for (Object v : filterVals) {
                        bindParam(qps, idx++, v);
                    }
                    qps.setInt(idx++, size);
                    qps.setLong(idx, (long) page * size);
                    try (ResultSet rs = qps.executeQuery()) {
                        while (rs.next()) {
                            items.add(readRow(rs));
                        }
                    }
                }
            }

            return Outcome.ok(new PageResult<>(items, page, size, totalItems, totalPages));
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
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
        String orderSql = SqlIdentifiers.formatOrderBySql(orderByClause);
        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);
        String sql = "SELECT * FROM " + SqlIdentifiers.quote(table, "table") + where + " ORDER BY " + orderSql;

        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            List<Map<String, Object>> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(ps, i + 1, filterVals.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(readRow(rs));
                    }
                }
            }
            return Outcome.ok(Collections.unmodifiableList(items));
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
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

        List<String> cols = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        for (Map.Entry<String, Object> e : updatedColumns.entrySet()) {
            String col = SqlIdentifiers.requireValidIdentifier(e.getKey(), "column");
            if ("id".equals(col) || "version".equals(col)) {
                continue;
            }
            cols.add(col);
            vals.add(e.getValue());
        }

        StringBuilder sql = new StringBuilder("UPDATE ").append(SqlIdentifiers.quote(table, "table")).append(" SET ");
        for (int i = 0; i < cols.size(); i++) {
            sql.append(SqlIdentifiers.quote(cols.get(i), "column")).append(" = ?, ");
        }
        sql.append("\"version\" = \"version\" + 1 WHERE \"id\" = ? AND \"version\" = ?");

        JdbcTxHandle externalTx = extractTx(txOrNull);
        if (externalTx != null) {
            return executeOptimisticInConnection(externalTx.connection(), table, id, expectedVersion, sql.toString(), vals);
        }

        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            conn.setAutoCommit(false);
            conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            Outcome<Map<String, Object>> outcome = executeOptimisticInConnection(
                    conn, table, id, expectedVersion, sql.toString(), vals);
            if (outcome.isOk()) {
                conn.commit();
            } else {
                rollbackSilent(conn);
            }
            return outcome;
        } catch (SQLException ex) {
            rollbackSilent(conn);
            return DbErrorMapper.map(ex, table);
        } finally {
            restoreAndClose(conn);
        }
    }

    private Outcome<Map<String, Object>> executeOptimisticInConnection(
            Connection conn,
            String table,
            UUID id,
            int expectedVersion,
            String updateSql,
            List<Object> vals
    ) {
        String idStr = id.toString();
        try {
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                int idx = 1;
                for (Object v : vals) {
                    bindParam(ps, idx++, v);
                }
                ps.setString(idx++, idStr);
                ps.setInt(idx, expectedVersion);
                updated = ps.executeUpdate();
            }

            if (updated == 1) {
                Map<String, Object> row = selectSingleById(conn, table, idStr, false);
                if (row != null) {
                    return Outcome.ok(row);
                }
                return notFound(table, id);
            }

            return disambiguateZeroUpdated(conn, table, id, expectedVersion);
        } catch (SQLException ex) {
            if (DbErrorMapper.isConcurrentUpdateConflict(ex)) {
                rollbackSilent(conn);
                return disambiguateWithFreshConnection(table, id, expectedVersion);
            }
            return DbErrorMapper.map(ex, table);
        }
    }

    private Outcome<Map<String, Object>> disambiguateZeroUpdated(
            Connection conn,
            String table,
            UUID id,
            int expectedVersion
    ) throws SQLException {
        String sql = "SELECT \"version\" FROM " + SqlIdentifiers.quote(table, "table") + " WHERE \"id\" = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return notFound(table, id);
                }
                int actualVer = rs.getInt(1);
                return versionConflict(table, id, expectedVersion, actualVer);
            }
        }
    }

    private Outcome<Map<String, Object>> disambiguateWithFreshConnection(
            String table,
            UUID id,
            int expectedVersion
    ) {
        try (Connection fresh = dataSource.getConnection()) {
            return disambiguateZeroUpdated(fresh, table, id, expectedVersion);
        } catch (SQLException ex) {
            return versionConflict(table, id, expectedVersion, expectedVersion + 1);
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

        List<String> cols = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        for (Map.Entry<String, Object> e : updatedColumns.entrySet()) {
            String col = SqlIdentifiers.requireValidIdentifier(e.getKey(), "column");
            if ("id".equals(col)) {
                continue;
            }
            cols.add(col);
            vals.add(e.getValue());
        }
        if (cols.isEmpty()) {
            return getById(txOrNull, table, id, false);
        }

        StringBuilder sql = new StringBuilder("UPDATE ").append(SqlIdentifiers.quote(table, "table")).append(" SET ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(SqlIdentifiers.quote(cols.get(i), "column")).append(" = ?");
        }
        sql.append(" WHERE \"id\" = ?");

        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                int idx = 1;
                for (Object v : vals) {
                    bindParam(ps, idx++, v);
                }
                ps.setString(idx, id.toString());
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                return notFound(table, id);
            }
            Map<String, Object> row = selectSingleById(conn, table, id.toString(), false);
            return row == null ? notFound(table, id) : Outcome.ok(row);
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Boolean> deleteById(Object txOrNull, String table, UUID id) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        Objects.requireNonNull(id, "id");
        String sql = "DELETE FROM " + SqlIdentifiers.quote(table, "table") + " WHERE \"id\" = ?";
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, id.toString());
                int deleted = ps.executeUpdate();
                if (deleted == 0) {
                    return notFound(table, id);
                }
                return Outcome.ok(Boolean.TRUE);
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Integer> deleteBy(Object txOrNull, String table, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);
        String sql = "DELETE FROM " + SqlIdentifiers.quote(table, "table") + where;
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(ps, i + 1, filterVals.get(i));
                }
                return Outcome.ok(ps.executeUpdate());
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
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
        String lCol = SqlIdentifiers.requireValidIdentifier(leftCol, "leftCol");
        String rCol = SqlIdentifiers.requireValidIdentifier(rightCol, "rightCol");
        Object lv = unwrapOpt(leftVal);
        Object rv = unwrapOpt(rightVal);

        String qJoin = SqlIdentifiers.quote(joinTable, "joinTable");
        String qLeft = SqlIdentifiers.quote(lCol, "leftCol");
        String qRight = SqlIdentifiers.quote(rCol, "rightCol");
        String checkSql = "SELECT 1 FROM " + qJoin + " WHERE " + qLeft + " = ? AND " + qRight + " = ?";
        String insertSql = "INSERT INTO " + qJoin + " (\"id\", " + qLeft + ", " + qRight + ", \"created_at\") VALUES (?, ?, ?, ?)";
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement cps = conn.prepareStatement(checkSql)) {
                bindParam(cps, 1, lv);
                bindParam(cps, 2, rv);
                try (ResultSet rs = cps.executeQuery()) {
                    if (rs.next()) {
                        return Outcome.ok(Boolean.FALSE);
                    }
                }
            }
            UUID linkId = UUID.nameUUIDFromBytes((joinTable + ":" + lv + ":" + rv).getBytes(StandardCharsets.UTF_8));
            try (PreparedStatement ips = conn.prepareStatement(insertSql)) {
                ips.setString(1, linkId.toString());
                bindParam(ips, 2, lv);
                bindParam(ips, 3, rv);
                bindParam(ips, 4, Instant.now());
                ips.executeUpdate();
            }
            return Outcome.ok(Boolean.TRUE);
        } catch (SQLException ex) {
            if ("23505".equals(ex.getSQLState())) {
                return Outcome.ok(Boolean.FALSE);
            }
            return DbErrorMapper.map(ex, joinTable);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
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
        String lCol = SqlIdentifiers.requireValidIdentifier(leftCol, "leftCol");
        String rCol = SqlIdentifiers.requireValidIdentifier(rightCol, "rightCol");
        Object lv = unwrapOpt(leftVal);
        Object rv = unwrapOpt(rightVal);

        String sql = "DELETE FROM " + SqlIdentifiers.quote(joinTable, "joinTable")
                + " WHERE " + SqlIdentifiers.quote(lCol, "leftCol") + " = ? AND " + SqlIdentifiers.quote(rCol, "rightCol") + " = ?";
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindParam(ps, 1, lv);
                bindParam(ps, 2, rv);
                return Outcome.ok(ps.executeUpdate() > 0);
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, joinTable);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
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
        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);
        String sql = "SELECT 1 FROM " + SqlIdentifiers.quote(table, "table") + where + " LIMIT 1";
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(ps, i + 1, filterVals.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return Outcome.ok(rs.next());
                }
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Integer> count(Object txOrNull, String table, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);
        String sql = "SELECT COUNT(*) FROM " + SqlIdentifiers.quote(table, "table") + where;
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(ps, i + 1, filterVals.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return Outcome.ok(rs.next() ? rs.getInt(1) : 0);
                }
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Integer> sumInt(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column");
        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);
        String sql = "SELECT COALESCE(SUM(" + SqlIdentifiers.quote(col, "column") + "), 0) FROM "
                + SqlIdentifiers.quote(table, "table") + where;
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(ps, i + 1, filterVals.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return Outcome.ok(rs.next() ? rs.getInt(1) : 0);
                }
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<BigDecimal> sumDec(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column");
        List<Object> filterVals = new ArrayList<>();
        String where = buildWhereClause(eqFilters, filterVals);
        String sql = "SELECT COALESCE(SUM(" + SqlIdentifiers.quote(col, "column") + "), 0) FROM "
                + SqlIdentifiers.quote(table, "table") + where;
        JdbcTxHandle activeTx = extractTx(txOrNull);
        Connection conn = null;
        try {
            conn = activeTx != null ? activeTx.connection() : dataSource.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < filterVals.size(); i++) {
                    bindParam(ps, i + 1, filterVals.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    BigDecimal v = rs.next() ? rs.getBigDecimal(1) : BigDecimal.ZERO;
                    return Outcome.ok(v == null ? BigDecimal.ZERO : v);
                }
            }
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        } finally {
            if (activeTx == null) {
                closeQuietly(conn);
            }
        }
    }

    @Override
    public Outcome<Map<String, Object>> upsert(
            Object txOrNull,
            String table,
            String conflictColumn,
            Map<String, Object> row
    ) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(conflictColumn, "conflictColumn");
        Object keyVal = unwrapOpt(row.get(col));
        if (keyVal != null) {
            Outcome<Map<String, Object>> existing = getBy(txOrNull, table, col, keyVal);
            if (existing.isOk()) {
                return existing;
            }
        }
        Outcome<Map<String, Object>> inserted = insert(txOrNull, table, row);
        if (inserted.isOk()) {
            return inserted;
        }
        if (inserted instanceof Outcome.Err<Map<String, Object>> err && "Unique".equals(err.variant()) && keyVal != null) {
            return getBy(txOrNull, table, col, keyVal);
        }
        return inserted;
    }

    @Override
    public Outcome<List<String>> distinctStrings(String table, String column) {
        SqlIdentifiers.requireValidIdentifier(table, "table");
        String col = SqlIdentifiers.requireValidIdentifier(column, "column");
        String qCol = SqlIdentifiers.quote(col, "column");
        String sql = "SELECT " + qCol + " FROM " + SqlIdentifiers.quote(table, "table") + " WHERE " + qCol + " IS NOT NULL";
        TreeSet<String> sorted = new TreeSet<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String raw = rs.getString(1);
                collectStringOrJsonArray(raw, sorted);
            }
            return Outcome.ok(List.copyOf(sorted));
        } catch (SQLException ex) {
            return DbErrorMapper.map(ex, table);
        }
    }

    private static void collectStringOrJsonArray(String raw, TreeSet<String> out) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            try {
                JsonNode node = StrictJsonCodec.readTree(trimmed);
                if (node != null && node.isArray()) {
                    for (JsonNode elem : node) {
                        if (elem != null && elem.isTextual() && !elem.textValue().isBlank()) {
                            out.add(elem.textValue());
                        }
                    }
                    return;
                }
            } catch (IllegalArgumentException ignored) {
                // Fall through as scalar string
            }
        }
        out.add(trimmed);
    }

    private static String buildWhereClause(Map<String, Object> eqFilters, List<Object> outVals) {
        if (eqFilters == null || eqFilters.isEmpty()) {
            return "";
        }
        List<String> clauses = new ArrayList<>();
        for (Map.Entry<String, Object> e : eqFilters.entrySet()) {
            String col = SqlIdentifiers.requireValidIdentifier(e.getKey(), "filter column");
            String qCol = SqlIdentifiers.quote(col, "filter column");
            Object unwrapped = unwrapOpt(e.getValue());
            if (unwrapped == null) {
                continue;
            }
            if (unwrapped instanceof DbFilterPredicate pred) {
                switch (pred) {
                    case DbFilterPredicate.ContainsTag ct -> {
                        clauses.add(qCol + " LIKE ?");
                        outVals.add("%\"" + ct.tag().replace("\"", "\\\"") + "\"%");
                    }
                    case DbFilterPredicate.FavoritedByUsername fb -> {
                        clauses.add(qCol + " IN (SELECT f.\"article_id\" FROM \"favorites\" f JOIN \"users\" u ON u.\"id\" = f.\"user_id\" WHERE u.\"username\" = ?)");
                        outVals.add(fb.username());
                    }
                    case DbFilterPredicate.FollowedByUser fl -> {
                        clauses.add(qCol + " IN (SELECT \"followed_id\" FROM \"follows\" WHERE \"follower_id\" = ?)");
                        outVals.add(fl.followerId().toString());
                    }
                }
            } else {
                clauses.add(qCol + " = ?");
                outVals.add(unwrapped);
            }
        }
        if (clauses.isEmpty()) {
            return "";
        }
        return " WHERE " + String.join(" AND ", clauses);
    }

    @Override
    public void close() {
        if (ownedPool != null && !ownedPool.isClosed()) {
            ownedPool.close();
        }
    }

    private static Map<String, Object> selectSingleById(
            Connection conn,
            String table,
            String idStr,
            boolean forUpdate
    ) throws SQLException {
        String sql = "SELECT * FROM " + SqlIdentifiers.quote(table, "table") + " WHERE \"id\" = ?" + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, idStr);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return readRow(rs);
            }
        }
    }

    private static Map<String, Object> readRow(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int count = meta.getColumnCount();
        Map<String, Object> row = new LinkedHashMap<>(count);
        for (int i = 1; i <= count; i++) {
            String label = meta.getColumnLabel(i).toLowerCase(Locale.ROOT);
            int type = meta.getColumnType(i);
            Object val = readColumnValue(rs, i, type);
            row.put(label, val);
        }
        return Collections.unmodifiableMap(row);
    }

    private static Object readColumnValue(ResultSet rs, int index, int sqlType) throws SQLException {
        return switch (sqlType) {
            case Types.TIMESTAMP_WITH_TIMEZONE -> {
                OffsetDateTime odt = rs.getObject(index, OffsetDateTime.class);
                yield odt == null ? null : odt.toInstant();
            }
            case Types.TIMESTAMP -> {
                Timestamp ts = rs.getTimestamp(index);
                yield ts == null ? null : ts.toInstant();
            }
            case Types.DECIMAL, Types.NUMERIC -> rs.getBigDecimal(index);
            case Types.INTEGER, Types.SMALLINT, Types.TINYINT -> {
                int v = rs.getInt(index);
                yield rs.wasNull() ? null : v;
            }
            case Types.BIGINT -> {
                long v = rs.getLong(index);
                yield rs.wasNull() ? null : v;
            }
            case Types.BOOLEAN, Types.BIT -> {
                boolean v = rs.getBoolean(index);
                yield rs.wasNull() ? null : v;
            }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> rs.getBytes(index);
            default -> {
                Object raw = rs.getObject(index);
                if (raw instanceof OffsetDateTime odt) {
                    yield odt.toInstant();
                }
                if (raw instanceof Timestamp ts) {
                    yield ts.toInstant();
                }
                if (raw instanceof UUID u) {
                    yield u.toString();
                }
                yield raw;
            }
        };
    }

    private static void bindParam(PreparedStatement ps, int index, Object rawValue) throws SQLException {
        Object val = unwrapOpt(rawValue);
        if (val == null) {
            ps.setObject(index, null);
        } else if (val instanceof UUID u) {
            ps.setString(index, u.toString());
        } else if (val instanceof Instant inst) {
            ps.setObject(index, OffsetDateTime.ofInstant(inst, ZoneOffset.UTC));
        } else if (val instanceof OffsetDateTime odt) {
            ps.setObject(index, odt);
        } else if (val instanceof BigDecimal bd) {
            ps.setBigDecimal(index, bd);
        } else if (val instanceof Integer i) {
            ps.setInt(index, i);
        } else if (val instanceof Long l) {
            ps.setLong(index, l);
        } else if (val instanceof Boolean b) {
            ps.setBoolean(index, b);
        } else if (val instanceof String s) {
            ps.setString(index, s);
        } else if (val instanceof List<?> list) {
            ps.setString(index, StrictJsonCodec.writeString(list));
        } else if (val instanceof byte[] bytes) {
            ps.setBytes(index, bytes);
        } else {
            ps.setObject(index, val);
        }
    }

    private static Object unwrapOpt(Object val) {
        if (val instanceof Opt.Some<?> s) {
            return s.value();
        }
        if (val instanceof Opt.None<?>) {
            return null;
        }
        return val;
    }

    private static Map<String, Object> normalizeMemoryMap(Map<String, Object> input) {
        Map<String, Object> normalized = new LinkedHashMap<>(input.size());
        for (Map.Entry<String, Object> e : input.entrySet()) {
            Object v = unwrapOpt(e.getValue());
            if (v instanceof UUID u) {
                v = u.toString();
            }
            normalized.put(e.getKey().toLowerCase(Locale.ROOT), v);
        }
        return Collections.unmodifiableMap(normalized);
    }

    private static <T> Outcome.Err<T> notFound(String table, UUID id) {
        return Outcome.err(
                "NotFound",
                Map.of("id", id.toString()),
                Map.of("port", "Db", "table", table, "id", id.toString())
        );
    }

    private static <T> Outcome.Err<T> notFoundBy(String table, String column, String val) {
        return Outcome.err(
                "NotFound",
                Map.of(column, val),
                Map.of("port", "Db", "table", table, "column", column)
        );
    }

    private static Outcome.Err<Map<String, Object>> versionConflict(
            String table,
            UUID id,
            int expected,
            int actual
    ) {
        return Outcome.err(
                "VersionConflict",
                Map.of("expected", expected, "actual", actual),
                Map.of(
                        "port", "Db",
                        "table", table,
                        "id", id.toString(),
                        "expected_ver", expected,
                        "actual_ver", actual
                )
        );
    }

    private static JdbcTxHandle extractTx(Object txOrNull) {
        Object u = unwrapOpt(txOrNull);
        if (u == null) {
            return null;
        }
        if (u instanceof JdbcTxHandle jdbcTx) {
            if (jdbcTx.isCompleted()) {
                throw new IllegalStateException("TxHandle has already been completed");
            }
            return jdbcTx;
        }
        throw new IllegalArgumentException("Incompatible TxHandle for JdbcDbPort: " + u.getClass().getName());
    }

    private static JdbcTxHandle requireJdbcTx(TxHandle tx) {
        Objects.requireNonNull(tx, "tx");
        if (tx instanceof JdbcTxHandle jdbcTx) {
            return jdbcTx;
        }
        throw new IllegalArgumentException("Expected JdbcTxHandle, got: " + tx.getClass().getName());
    }

    private static void rollbackSilent(Connection conn) {
        if (conn != null) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
            }
        }
    }

    private static void restoreAndClose(Connection conn) {
        if (conn != null) {
            try {
                conn.setAutoCommit(true);
            } catch (SQLException ignored) {
            }
            closeQuietly(conn);
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
            }
        }
    }

    private static String envOrFallback(String primary, String legacy, String fallback) {
        String val = System.getenv(primary);
        if (val != null && !val.isBlank()) {
            return val;
        }
        String leg = System.getenv(legacy);
        return (leg == null || leg.isBlank()) ? fallback : leg;
    }

    private static final class JdbcTxHandle implements TxHandle {
        private final String txId;
        private final Connection connection;
        private final AtomicBoolean completed = new AtomicBoolean(false);

        private JdbcTxHandle(String txId, Connection connection) {
            this.txId = txId;
            this.connection = connection;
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

        Connection connection() {
            return connection;
        }

        @Override
        public void close() {
            if (markCompleted()) {
                rollbackSilent(connection);
                restoreAndClose(connection);
            }
        }
    }
}
