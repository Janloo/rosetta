package dev.rosetta.compiler.lir;

import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Synthesizes deterministic, portable SQL DDL ({@code CREATE TABLE IF NOT EXISTS})
 * compatible with PostgreSQL and H2 ({@code MODE=PostgreSQL}) from {@code @table} HIR schemas.
 */
public final class SqlDdlSynthesizer {

    private SqlDdlSynthesizer() {
    }

    public static String synthesize(Map<String, HirType> schemas) {
        StringBuilder sb = new StringBuilder();
        for (HirType type : schemas.values()) {
            if (type instanceof HirType.RecordType rec && rec.tableName() != null && !rec.tableName().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                appendCreateTable(sb, rec);
            }
        }
        return sb.toString();
    }

    private static String q(String ident) {
        return "\"" + ident + "\"";
    }

    private static void appendCreateTable(StringBuilder sb, HirType.RecordType rec) {
        String table = rec.tableName().toLowerCase(Locale.ROOT);
        sb.append("CREATE TABLE IF NOT EXISTS ").append(q(table)).append(" (\n");

        List<String> lines = new ArrayList<>();
        List<String> constraints = new ArrayList<>();

        for (FieldSpec field : rec.fields()) {
            String col = camelToSnake(field.name());
            String qCol = q(col);
            boolean nullable = field.type() instanceof HirType.OptType;
            HirType coreType = nullable ? ((HirType.OptType) field.type()).element() : field.type();

            StringBuilder colDef = new StringBuilder("  ")
                    .append(qCol)
                    .append(' ')
                    .append(sqlColumnType(coreType));

            if (field.primaryKey()) {
                colDef.append(" PRIMARY KEY");
            } else if (!nullable) {
                colDef.append(" NOT NULL");
            }

            if (field.defaultValue() != null) {
                colDef.append(" DEFAULT ").append(sqlDefaultLiteral(field.defaultValue()));
            } else if (coreType instanceof HirType.ListType) {
                colDef.append(" DEFAULT '[]'");
            }
            lines.add(colDef.toString());

            if (field.uniqueConstraint() != null && !field.uniqueConstraint().isBlank()) {
                constraints.add("  CONSTRAINT " + q(field.uniqueConstraint().toLowerCase(Locale.ROOT))
                        + " UNIQUE (" + qCol + ")");
            }

            String checkExpr = buildCheckPredicate(qCol, coreType);
            if (checkExpr != null) {
                constraints.add("  CONSTRAINT " + q("ck_" + table + "_" + col) + " CHECK (" + checkExpr + ")");
            }
        }

        if ("follows".equals(table) && rec.field("followerId") != null && rec.field("followedId") != null) {
            constraints.add("  CONSTRAINT \"uq_follows_pair\" UNIQUE (\"follower_id\", \"followed_id\")");
        }
        if ("favorites".equals(table) && rec.field("userId") != null && rec.field("articleId") != null) {
            constraints.add("  CONSTRAINT \"uq_favorites_pair\" UNIQUE (\"user_id\", \"article_id\")");
        }

        lines.addAll(constraints);
        sb.append(String.join(",\n", lines));
        sb.append("\n);\n");
        if (rec.field("status") != null && rec.field("createdAt") != null && rec.field("id") != null) {
            sb.append("CREATE INDEX IF NOT EXISTS ")
                    .append(q("idx_" + table + "_status_created"))
                    .append(" ON ")
                    .append(q(table))
                    .append(" (\"status\", \"created_at\" DESC, \"id\" ASC);\n");
        }
    }

    private static String sqlColumnType(HirType type) {
        return switch (type) {
            case HirType.PrimType p -> switch (p.kind()) {
                case UUID -> "VARCHAR(36)";
                case STR -> {
                    Integer max = p.refinement().maxLen();
                    yield (max != null && max <= 4000) ? "VARCHAR(" + max + ")" : "TEXT";
                }
                case INT -> "INTEGER";
                case DEC -> "DECIMAL(19, 4)";
                case BOOL -> "BOOLEAN";
                case TIME -> "TIMESTAMP WITH TIME ZONE";
                case DATE -> "VARCHAR(10)";
                case BYTES -> "BYTEA";
                default -> "TEXT";
            };
            case HirType.EnumType en -> {
                int maxLen = 0;
                for (String variant : en.variants()) {
                    if (variant.length() > maxLen) {
                        maxLen = variant.length();
                    }
                }
                if (maxLen <= 3) {
                    yield "VARCHAR(3)";
                }
                if (maxLen <= 16) {
                    yield "VARCHAR(16)";
                }
                yield "VARCHAR(64)";
            }
            case HirType.ListType ignored -> "VARCHAR(1024)";
            default -> "TEXT";
        };
    }

    private static String sqlDefaultLiteral(Object val) {
        if (val instanceof String s) {
            return "'" + s.replace("'", "''") + "'";
        }
        if (val instanceof Boolean b) {
            return b ? "TRUE" : "FALSE";
        }
        if (val instanceof BigDecimal bd) {
            return bd.toPlainString();
        }
        return String.valueOf(val);
    }

    private static String buildCheckPredicate(String col, HirType type) {
        if (type instanceof HirType.EnumType en && !en.variants().isEmpty()) {
            List<String> quoted = en.variants().stream()
                    .map(v -> "'" + v.replace("'", "''") + "'")
                    .toList();
            return col + " IN (" + String.join(", ", quoted) + ")";
        }
        if (type instanceof HirType.PrimType p) {
            RefinementSpec r = p.refinement();
            List<String> preds = new ArrayList<>();
            if (p.kind() == PrimKind.INT) {
                if (r.minInt() != null) preds.add(col + " >= " + r.minInt());
                if (r.maxInt() != null) preds.add(col + " <= " + r.maxInt());
            } else if (p.kind() == PrimKind.DEC) {
                if (r.minDec() != null) preds.add(col + " >= " + r.minDec().toPlainString());
                if (r.exclusiveMinDec() != null) preds.add(col + " > " + r.exclusiveMinDec().toPlainString());
                if (r.maxDec() != null) preds.add(col + " <= " + r.maxDec().toPlainString());
                if (r.exclusiveMaxDec() != null) preds.add(col + " < " + r.exclusiveMaxDec().toPlainString());
            }
            if (!preds.isEmpty()) {
                return String.join(" AND ", preds);
            }
        }
        return null;
    }

    public static String camelToSnake(String ident) {
        if (ident == null || ident.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(ident.length() + 4);
        for (int i = 0; i < ident.length(); i++) {
            char c = ident.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (i > 0 && ident.charAt(i - 1) != '_') {
                    sb.append('_');
                }
                sb.append((char) (c + ('a' - 'A')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
