import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;

/**
 * Implementation-agnostic JDBC black-box probe for Rosetta Bench-01.
 *
 * Usage:
 *   java -cp <driver.jar> DbProbe.java <jdbcUrl> <user> <password> <mode> <sql> [params...]
 *
 * Modes:
 *   query -> prints JSON array of row objects (lowercase column names)
 *   exec  -> executes DDL/DML and prints {"updated": N}
 *
 * Parameter type prefixes:
 *   null:           -> SQL NULL
 *   str:<value>     -> String (escape hatch for literal prefix values)
 *   int:<value>     -> 32-bit Integer
 *   long:<value>    -> 64-bit Long
 *   num:<value>     -> BigDecimal
 *   dec:<value>     -> BigDecimal
 *   bool:<value>    -> Boolean
 *   ts:<iso8601>    -> OffsetDateTime (UTC/offset ISO-8601)
 *   (no prefix)     -> String
 */
public class DbProbe {

    public static void main(String[] args) {
        if (args.length < 5) {
            System.err.println(
                "Usage: DbProbe.java <jdbcUrl> <user> <password> <mode:query|exec> <sql> [params...]"
            );
            System.exit(2);
        }

        String jdbcUrl = args[0];
        String user = args[1];
        String password = args[2];
        String mode = args[3].toLowerCase(Locale.ROOT);
        String sql = args[4];

        if (!"query".equals(mode) && !"exec".equals(mode)) {
            System.err.println("Unsupported mode '" + mode + "'. Expected 'query' or 'exec'.");
            System.exit(2);
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            if (args.length == 5) {
                try (Statement st = conn.createStatement()) {
                    if ("query".equals(mode)) {
                        try (ResultSet rs = st.executeQuery(sql)) {
                            System.out.println(resultSetToJson(rs));
                        }
                    } else {
                        int updated = st.executeUpdate(sql);
                        System.out.println("{\"updated\":" + updated + "}");
                    }
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (int i = 5; i < args.length; i++) {
                        bindParam(ps, i - 4, args[i]);
                    }
                    if ("query".equals(mode)) {
                        try (ResultSet rs = ps.executeQuery()) {
                            System.out.println(resultSetToJson(rs));
                        }
                    } else {
                        int updated = ps.executeUpdate();
                        System.out.println("{\"updated\":" + updated + "}");
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println(
                "SQL_ERROR sqlState=" + e.getSQLState()
                    + " errorCode=" + e.getErrorCode()
                    + " message=" + e.getMessage()
            );
            System.exit(1);
        } catch (Exception e) {
            System.err.println("PROBE_ERROR " + e.getClass().getName() + ": " + e.getMessage());
            System.exit(1);
        }
    }

    private static void bindParam(PreparedStatement ps, int index, String raw) throws SQLException {
        if ("null:".equals(raw)) {
            ps.setNull(index, Types.NULL);
            return;
        }
        if (raw.startsWith("str:")) {
            ps.setString(index, raw.substring(4));
            return;
        }
        if (raw.startsWith("int:")) {
            ps.setInt(index, Integer.parseInt(raw.substring(4)));
            return;
        }
        if (raw.startsWith("long:")) {
            ps.setLong(index, Long.parseLong(raw.substring(5)));
            return;
        }
        if (raw.startsWith("num:")) {
            ps.setBigDecimal(index, new BigDecimal(raw.substring(4)));
            return;
        }
        if (raw.startsWith("dec:")) {
            ps.setBigDecimal(index, new BigDecimal(raw.substring(4)));
            return;
        }
        if (raw.startsWith("bool:")) {
            ps.setBoolean(index, Boolean.parseBoolean(raw.substring(5)));
            return;
        }
        if (raw.startsWith("ts:")) {
            String iso = raw.substring(3);
            try {
                OffsetDateTime odt = OffsetDateTime.parse(iso);
                ps.setObject(index, odt);
            } catch (Exception ignored) {
                Instant instant = Instant.parse(iso);
                ps.setTimestamp(index, Timestamp.from(instant));
            }
            return;
        }
        ps.setString(index, raw);
    }

    private static String resultSetToJson(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int colCount = meta.getColumnCount();
        String[] colNames = new String[colCount];
        for (int c = 1; c <= colCount; c++) {
            String label = meta.getColumnLabel(c);
            if (label == null || label.isEmpty()) {
                label = meta.getColumnName(c);
            }
            colNames[c - 1] = label.toLowerCase(Locale.ROOT);
        }

        StringBuilder sb = new StringBuilder(256);
        sb.append('[');
        boolean firstRow = true;
        while (rs.next()) {
            if (!firstRow) {
                sb.append(',');
            }
            firstRow = false;
            sb.append('{');
            for (int c = 1; c <= colCount; c++) {
                if (c > 1) {
                    sb.append(',');
                }
                sb.append(quoteJson(colNames[c - 1])).append(':');
                Object val = rs.getObject(c);
                sb.append(formatJsonValue(val));
            }
            sb.append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    private static String formatJsonValue(Object val) {
        if (val == null) {
            return "null";
        }
        if (val instanceof BigDecimal bd) {
            return bd.toPlainString();
        }
        if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
            return val.toString();
        }
        if (val instanceof Double d) {
            return Double.isFinite(d) ? d.toString() : quoteJson(d.toString());
        }
        if (val instanceof Float f) {
            return Float.isFinite(f) ? f.toString() : quoteJson(f.toString());
        }
        if (val instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (val instanceof OffsetDateTime odt) {
            return quoteJson(odt.toInstant().toString());
        }
        if (val instanceof Timestamp ts) {
            return quoteJson(ts.toInstant().toString());
        }
        if (val instanceof Instant inst) {
            return quoteJson(inst.toString());
        }
        if (val instanceof LocalDateTime ldt) {
            return quoteJson(ldt.toInstant(ZoneOffset.UTC).toString());
        }
        if (val instanceof byte[] bytes) {
            return quoteJson(new String(bytes, StandardCharsets.UTF_8));
        }
        return quoteJson(val.toString());
    }

    private static String quoteJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
