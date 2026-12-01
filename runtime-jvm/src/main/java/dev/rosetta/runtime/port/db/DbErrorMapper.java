package dev.rosetta.runtime.port.db;

import dev.rosetta.runtime.core.Outcome;

import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Normalizes PostgreSQL and H2 ({@code MODE=PostgreSQL}) {@link SQLException}s
 * into closed Rosetta error variants ({@code Unique}, {@code Check}, {@code FkConflict}, {@code DbIo})
 * without leaking raw SQL statements or Java stack traces.
 */
public final class DbErrorMapper {

    private static final Pattern PG_UNIQUE_CONSTRAINT = Pattern.compile(
            "violates unique constraint \"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_KEY_COLUMN = Pattern.compile(
            "Key \\(([a-zA-Z0-9_]+)\\)=", Pattern.CASE_INSENSITIVE);
    private static final Pattern H2_UNIQUE_INDEX = Pattern.compile(
            "\"?(?:[a-z0-9_]+\\.)?([a-z0-9_]+?)(?:_index_[a-z0-9_]+)?\\s+on\\s+(?:[a-z0-9_]+\\.)?[a-z0-9_]+\\(([a-z0-9_]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern GENERIC_UQ_NAME = Pattern.compile(
            "\\b((?:uq|pk)_[a-z0-9_]+?)(?:_index_[a-z0-9_]+)?\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern PG_CHECK_CONSTRAINT = Pattern.compile(
            "violates check constraint \"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern H2_CHECK_CONSTRAINT = Pattern.compile(
            "Check constraint violation:\\s*\"(?:[a-z0-9_]+\\.)?([a-z0-9_]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern GENERIC_CK_NAME = Pattern.compile(
            "\\b(ck_[a-z0-9_]+)\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern PG_FK_CONSTRAINT = Pattern.compile(
            "violates foreign key constraint \"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern GENERIC_FK_NAME = Pattern.compile(
            "\\b(fk_[a-z0-9_]+)\\b", Pattern.CASE_INSENSITIVE);

    private DbErrorMapper() {
    }

    public static <T> Outcome.Err<T> map(SQLException ex, String table) {
        String rawState = ex.getSQLState();
        String sqlState = rawState == null ? "HY000" : rawState;
        String safeTable = table == null ? "" : table;
        String rawMsg = ex.getMessage() == null ? "" : ex.getMessage();

        if ("23505".equals(sqlState)) {
            String constraint = extractUniqueConstraint(rawMsg);
            String field = extractUniqueField(rawMsg, constraint);
            return Outcome.err(
                    "Unique",
                    Map.of("constraint", constraint, "field", field),
                    Map.of(
                            "port", "Db",
                            "sql", "23505",
                            "constraint", constraint,
                            "table", safeTable,
                            "field", field
                    )
            );
        }

        if ("23514".equals(sqlState) || "23513".equals(sqlState)) {
            String constraint = extractCheckConstraint(rawMsg);
            return Outcome.err(
                    "Check",
                    Map.of("constraint", constraint),
                    Map.of(
                            "port", "Db",
                            "sql", "23514",
                            "ck", constraint,
                            "constraint", constraint,
                            "table", safeTable
                    )
            );
        }

        if ("23503".equals(sqlState) || "23506".equals(sqlState)) {
            String constraint = extractFkConstraint(rawMsg);
            return Outcome.err(
                    "FkConflict",
                    Map.of("constraint", constraint),
                    Map.of(
                            "port", "Db",
                            "sql", "23503",
                            "constraint", constraint,
                            "table", safeTable
                    )
            );
        }

        boolean retryable = sqlState.startsWith("08") || ex instanceof SQLTransientException;
        String categoryMsg = retryable ? "Database connectivity failure" : "Database operation failed";
        return Outcome.err(
                "DbIo",
                Map.of("sqlstate", sqlState, "msg", categoryMsg),
                Map.of(
                        "port", "Db",
                        "sql", sqlState,
                        "table", safeTable,
                        "retryable", retryable
                )
        );
    }

    public static boolean isConcurrentUpdateConflict(SQLException ex) {
        String sqlState = ex.getSQLState();
        return "90131".equals(sqlState) || "40001".equals(sqlState);
    }

    private static String extractUniqueConstraint(String msg) {
        Matcher pg = PG_UNIQUE_CONSTRAINT.matcher(msg);
        if (pg.find()) {
            return pg.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher h2 = H2_UNIQUE_INDEX.matcher(msg);
        if (h2.find()) {
            return h2.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher gen = GENERIC_UQ_NAME.matcher(msg);
        if (gen.find()) {
            return gen.group(1).toLowerCase(Locale.ROOT);
        }
        return "unique_constraint";
    }

    private static String extractUniqueField(String msg, String constraint) {
        Matcher pgCol = PG_KEY_COLUMN.matcher(msg);
        if (pgCol.find()) {
            return pgCol.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher h2 = H2_UNIQUE_INDEX.matcher(msg);
        if (h2.find()) {
            return h2.group(2).toLowerCase(Locale.ROOT);
        }
        int lastUnderscore = constraint.lastIndexOf('_');
        if (lastUnderscore > 0 && lastUnderscore + 1 < constraint.length()) {
            return constraint.substring(lastUnderscore + 1);
        }
        return "unknown";
    }

    private static String extractCheckConstraint(String msg) {
        Matcher pg = PG_CHECK_CONSTRAINT.matcher(msg);
        if (pg.find()) {
            return pg.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher h2 = H2_CHECK_CONSTRAINT.matcher(msg);
        if (h2.find()) {
            return h2.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher gen = GENERIC_CK_NAME.matcher(msg);
        if (gen.find()) {
            return gen.group(1).toLowerCase(Locale.ROOT);
        }
        return "check_constraint";
    }

    private static String extractFkConstraint(String msg) {
        Matcher pg = PG_FK_CONSTRAINT.matcher(msg);
        if (pg.find()) {
            return pg.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher gen = GENERIC_FK_NAME.matcher(msg);
        if (gen.find()) {
            return gen.group(1).toLowerCase(Locale.ROOT);
        }
        return "fk_constraint";
    }
}
