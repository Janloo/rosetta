package dev.rosetta.runtime.port.db;

import dev.rosetta.runtime.port.mem.JvmSha256Port;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic, idempotent SQL schema migrator compatible with both H2 ({@code MODE=PostgreSQL})
 * and PostgreSQL 15+.
 */
public final class SchemaMigrator {

    private static final String HISTORY_DDL = """
            CREATE TABLE IF NOT EXISTS rosetta_schema_history (
                script_sha256 VARCHAR(64) NOT NULL,
                applied_at TIMESTAMP WITH TIME ZONE NOT NULL,
                CONSTRAINT pk_rosetta_schema_history PRIMARY KEY (script_sha256)
            )
            """;

    private SchemaMigrator() {
    }

    public static void migrate(DataSource dataSource, String ddlScript) {
        Objects.requireNonNull(dataSource, "dataSource");
        if (ddlScript == null || ddlScript.isBlank()) {
            return;
        }
        String hash = JvmSha256Port.INSTANCE.sha256Hex(ddlScript.getBytes(StandardCharsets.UTF_8));
        List<String> statements = splitSqlStatements(ddlScript);
        if (statements.isEmpty()) {
            return;
        }

        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (Statement st = conn.createStatement()) {
                    st.execute(HISTORY_DDL);
                }
                if (isAlreadyApplied(conn, hash)) {
                    conn.commit();
                    return;
                }
                for (String sql : statements) {
                    try (Statement st = conn.createStatement()) {
                        st.execute(sql);
                    } catch (SQLException ex) {
                        if (!isObjectAlreadyExists(ex)) {
                            throw ex;
                        }
                    }
                }
                recordApplied(conn, hash);
                conn.commit();
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                throw new IllegalStateException("Failed to execute SQL schema migration", ex);
            } finally {
                try {
                    conn.setAutoCommit(origAuto);
                } catch (SQLException ignored) {
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire connection for schema migration", ex);
        }
    }

    private static boolean isAlreadyApplied(Connection conn, String hash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM rosetta_schema_history WHERE script_sha256 = ?")) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void recordApplied(Connection conn, String hash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO rosetta_schema_history (script_sha256, applied_at) VALUES (?, ?)")) {
            ps.setString(1, hash);
            ps.setObject(2, OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
            ps.executeUpdate();
        }
    }

    private static boolean isObjectAlreadyExists(SQLException ex) {
        String state = ex.getSQLState();
        // PostgreSQL: 42P07 (duplicate_table / index), 42710 (duplicate_object)
        // H2: 42S01 (table exists), 42S11 (index exists), 90078 (constraint exists)
        return "42P07".equals(state)
                || "42710".equals(state)
                || "42S01".equals(state)
                || "42S11".equals(state)
                || "90078".equals(state);
    }

    public static List<String> splitSqlStatements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        int len = script.length();
        int i = 0;
        while (i < len) {
            char c = script.charAt(i);
            if (!inSingleQuote && c == '-' && i + 1 < len && script.charAt(i + 1) == '-') {
                while (i < len && script.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '\'') {
                current.append(c);
                if (inSingleQuote && i + 1 < len && script.charAt(i + 1) == '\'') {
                    current.append('\'');
                    i += 2;
                    continue;
                }
                inSingleQuote = !inSingleQuote;
                i++;
                continue;
            }
            if (!inSingleQuote && c == ';') {
                String stmt = current.toString().trim();
                if (!stmt.isEmpty()) {
                    out.add(stmt);
                }
                current.setLength(0);
                i++;
                continue;
            }
            current.append(c);
            i++;
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            out.add(tail);
        }
        return List.copyOf(out);
    }
}
