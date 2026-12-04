package dev.rosetta.compiler.backend.jvm;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.runtime.core.FieldDescriptor;
import dev.rosetta.runtime.core.FieldKind;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.RosettaRecord;
import dev.rosetta.runtime.core.SchemaDescriptor;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Unit;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.ExtPort;
import dev.rosetta.runtime.port.HashPort;
import dev.rosetta.runtime.port.IdPort;
import dev.rosetta.runtime.port.auth.JwtAuthPort;
import dev.rosetta.runtime.port.auth.PureAuthPort;
import dev.rosetta.runtime.port.db.DbFilterPredicate;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.fs.FsWriteResult;
import dev.rosetta.runtime.port.fs.NioFsPort;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.HttpReq;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.JvmSha256Port;
import dev.rosetta.runtime.port.mem.MemDbPort;
import dev.rosetta.runtime.port.mem.MemFsPort;
import dev.rosetta.runtime.port.mem.MemHttpPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure runtime support template remapped via ASM {@code ClassRemapper} into each compiled module's
 * {@code $RosettaRt} class.
 * <p>
 * STRICT INVARIANTS:
 * 1) ZERO references to {@code dev.rosetta.compiler.**}.
 * 2) ZERO inner classes, enum switches, or lambdas.
 * 3) ZERO direct I/O, reflection, {@code System.exit}, or {@code System.getenv} calls.
 */
public final class RuntimeSupportTemplate {

    private RuntimeSupportTemplate() {
    }

    public static Object add(Object a, Object b) {
        if (a instanceof String || b instanceof String) {
            return Values.asString(a) + Values.asString(b);
        }
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            return Values.asDec(a).add(Values.asDec(b));
        }
        long sum = Values.asLong(a) + Values.asLong(b);
        if (sum >= Integer.MIN_VALUE && sum <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) sum);
        }
        return Long.valueOf(sum);
    }

    public static Object sub(Object a, Object b) {
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            return Values.asDec(a).subtract(Values.asDec(b));
        }
        long diff = Values.asLong(a) - Values.asLong(b);
        if (diff >= Integer.MIN_VALUE && diff <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) diff);
        }
        return Long.valueOf(diff);
    }

    public static Object mul(Object a, Object b) {
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            return Values.asDec(a).multiply(Values.asDec(b));
        }
        long prod = Values.asLong(a) * Values.asLong(b);
        if (prod >= Integer.MIN_VALUE && prod <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) prod);
        }
        return Long.valueOf(prod);
    }

    public static Object div(Object a, Object b) {
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            return Values.asDec(a).divide(Values.asDec(b), 6, RoundingMode.HALF_UP);
        }
        long quot = Values.asLong(a) / Values.asLong(b);
        return Integer.valueOf((int) quot);
    }

    public static Object mod(Object a, Object b) {
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            return Values.asDec(a).remainder(Values.asDec(b));
        }
        long rem = Values.asLong(a) % Values.asLong(b);
        return Integer.valueOf((int) rem);
    }

    public static Object neg(Object a) {
        if (a instanceof BigDecimal bd) {
            return bd.negate();
        }
        long v = -Values.asLong(a);
        if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) v);
        }
        return Long.valueOf(v);
    }

    public static Boolean cmp(String op, Object a, Object b) {
        if ("==".equals(op)) {
            return Boolean.valueOf(Values.eq(a, b));
        }
        if ("!=".equals(op)) {
            return Boolean.valueOf(!Values.eq(a, b));
        }
        int c;
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            c = Values.asDec(a).compareTo(Values.asDec(b));
        } else {
            c = Long.compare(Values.asLong(a), Values.asLong(b));
        }
        if ("<".equals(op)) {
            return Boolean.valueOf(c < 0);
        }
        if ("<=".equals(op)) {
            return Boolean.valueOf(c <= 0);
        }
        if (">".equals(op)) {
            return Boolean.valueOf(c > 0);
        }
        if (">=".equals(op)) {
            return Boolean.valueOf(c >= 0);
        }
        throw new IllegalArgumentException("Unsupported comparison operator: " + op);
    }

    public static Map<String, Object> buildRecord(Object spreadOrNull, Object[] kvPairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (spreadOrNull != null) {
            out.putAll(Values.asMap(spreadOrNull));
        }
        for (int i = 0; i < kvPairs.length; i += 2) {
            out.put((String) kvPairs[i], kvPairs[i + 1]);
        }
        return Collections.unmodifiableMap(out);
    }

    public static List<Object> buildList(Object[] elems) {
        List<Object> list = new ArrayList<>(elems.length);
        Collections.addAll(list, elems);
        return Collections.unmodifiableList(list);
    }

    public static boolean matchesVariant(Object val, String variantName) {
        if (val instanceof Outcome.Err<?> err) {
            return variantName.equals(err.variant());
        }
        if (val instanceof Opt.Some<?>) {
            return "Some".equals(variantName);
        }
        if (val instanceof Opt.None<?>) {
            return "None".equals(variantName);
        }
        if (val instanceof String s) {
            return variantName.equals(s);
        }
        if (val instanceof Map<?, ?> m) {
            return variantName.equals(m.get("$tag"));
        }
        return false;
    }

    public static Object extractVariantBinding(Object val, String fieldName, int index) {
        if (val instanceof Opt.Some<?> s) {
            return s.value();
        }
        if (val instanceof Outcome.Err<?> err) {
            Map<String, Object> fields = err.fields();
            if (fieldName != null && fields.containsKey(fieldName)) {
                return fields.get(fieldName);
            }
            int i = 0;
            for (Object fv : fields.values()) {
                if (i == index) {
                    return fv;
                }
                i++;
            }
            return "";
        }
        if (val instanceof Map<?, ?> m && fieldName != null) {
            return m.get(fieldName);
        }
        return val;
    }

    public static Outcome<Object> httpBind(
            EvidenceVector ports,
            Object triggerInput,
            String source,
            SchemaDescriptor schema,
            boolean optional
    ) {
        if (optional && "body".equals(source)) {
            if (triggerInput == null) {
                return Outcome.ok(Opt.none());
            }
            if (triggerInput instanceof HttpIngress hi && (hi.rawBody() == null || hi.rawBody().isBlank())) {
                return Outcome.ok(Opt.none());
            }
            Outcome<HttpReq> bound = ports.http().bind(triggerInput, null, null, schema);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindErr(err);
            }
            return Outcome.ok(Opt.some(bound.unwrap().bodyMap()));
        }

        Outcome<HttpReq> out;
        if (source.startsWith("path.")) {
            out = optional
                    ? ports.http().bindOpt(triggerInput, schema, null, null)
                    : ports.http().bind(triggerInput, schema, null, null);
            if (out instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindErr(err);
            }
            String param = source.substring(5);
            Object v = out.unwrap().pathParam(param);
            return Outcome.ok(optional ? Opt.ofNullable(v) : v);
        }
        if ("path".equals(source)) {
            out = ports.http().bind(triggerInput, schema, null, null);
            if (out instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindErr(err);
            }
            return Outcome.ok(optional ? Opt.some(out.unwrap().path()) : out.unwrap().path());
        }
        if ("query".equals(source)) {
            out = ports.http().bind(triggerInput, null, schema, null);
            if (out instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindErr(err);
            }
            return Outcome.ok(optional ? Opt.some(out.unwrap().query()) : out.unwrap().query());
        }
        out = ports.http().bind(triggerInput, null, null, schema);
        if (out instanceof Outcome.Err<HttpReq> err) {
            return mapHttpBindErr(err);
        }
        return Outcome.ok(out.unwrap().bodyMap());
    }

    public static Outcome<Object> httpParseBody(EvidenceVector ports, Object triggerInput) {
        Outcome<Unit> out = ports.http().parseBody(triggerInput);
        if (out instanceof Outcome.Err<Unit> err) {
            return mapHttpBindErr(err);
        }
        return Outcome.ok(Unit.INSTANCE);
    }

    private static Outcome<Object> mapHttpBindErr(Outcome.Err<?> err) {
        String v = err.variant();
        if ("ValidationErr".equals(v)) {
            Object violations = err.fields().get("violations");
            List<?> safeList = violations instanceof List<?> l ? l : List.of();
            return Outcome.err("Invalid", Map.of("errors", safeList), err.causeMeta());
        }
        Object msgObj = err.fields().get("msg");
        String msg = msgObj == null ? "Malformed or invalid HTTP input" : String.valueOf(msgObj);
        return Outcome.err("BadRequest", Map.of("msg", msg), err.causeMeta());
    }

    public static Outcome<Object> httpRequireAuth(EvidenceVector ports, Object triggerInput) {
        String token = extractBearerOrTokenHeader(triggerInput);
        if (token == null || token.isBlank()) {
            return Outcome.err(
                    "Unauthorized",
                    Map.of("msg", "Authentication required"),
                    Map.of("port", "Http", "header", "Authorization")
            );
        }
        Outcome<java.util.UUID> verified = ports.auth().verifyToken(token);
        if (verified instanceof Outcome.Err<java.util.UUID> err) {
            return err.retype();
        }
        return Outcome.ok(verified.unwrap());
    }

    public static Opt<Object> httpOptionalAuth(EvidenceVector ports, Object triggerInput) {
        String token = extractBearerOrTokenHeader(triggerInput);
        if (token == null || token.isBlank()) {
            return Opt.none();
        }
        Outcome<java.util.UUID> verified = ports.auth().verifyToken(token);
        if (verified instanceof Outcome.Ok<java.util.UUID> ok) {
            return Opt.some(ok.value());
        }
        return Opt.none();
    }

    private static String extractBearerOrTokenHeader(Object triggerInput) {
        if (!(triggerInput instanceof HttpIngress hi)) {
            return null;
        }
        Map<String, String> headers = hi.headers();
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        String raw = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if ("authorization".equalsIgnoreCase(e.getKey())) {
                raw = e.getValue();
                break;
            }
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("token ")) {
            return trimmed.substring(6).trim();
        }
        if (lower.startsWith("bearer ")) {
            return trimmed.substring(7).trim();
        }
        return null;
    }

    public static String authHashPassword(EvidenceVector ports, Object rawObj) {
        return ports.auth().hashPassword(Values.asString(rawObj));
    }

    public static Boolean authVerifyPassword(EvidenceVector ports, Object rawObj, Object hashObj) {
        return Boolean.valueOf(ports.auth().verifyPassword(Values.asString(rawObj), Values.asString(hashObj)));
    }

    public static String authIssueToken(EvidenceVector ports, Object userIdObj) {
        return ports.auth().issueToken(Values.asUuid(userIdObj));
    }

    public static Outcome<Object> authVerifyToken(EvidenceVector ports, Object tokenObj) {
        Outcome<java.util.UUID> out = ports.auth().verifyToken(Values.asString(tokenObj));
        if (out instanceof Outcome.Err<java.util.UUID> err) {
            return err.retype();
        }
        return Outcome.ok(out.unwrap());
    }

    public static HttpOut httpReply(EvidenceVector ports, Object status, Object body) {
        return ports.http().reply(Values.asInt(status), body);
    }

    @SuppressWarnings("unchecked")
    public static HttpOut httpReplyHeaders(EvidenceVector ports, Object status, Object body, Object headers) {
        Map<String, Object> raw = Values.asMap(headers);
        Map<String, String> strHeaders = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            strHeaders.put(e.getKey(), Values.asString(e.getValue()));
        }
        return ports.http().reply(Values.asInt(status), body, strHeaders);
    }

    public static HttpOut httpEmpty(EvidenceVector ports, Object status) {
        return ports.http().empty(Values.asInt(status));
    }

    @SuppressWarnings("unchecked")
    public static HttpOut httpFail3(EvidenceVector ports, Object statusObj, Object codeObj, Object detail) {
        int status = Values.asInt(statusObj);
        String code = Values.asString(codeObj);
        String category = inferCategory(status);
        if (detail instanceof List<?> list) {
            return ports.http().fail(status, code, category, "Request validation failed", (List<FieldViolation>) list);
        }
        String msg = detail == null ? "" : String.valueOf(detail);
        return ports.http().fail(status, code, category, msg, List.of());
    }

    @SuppressWarnings("unchecked")
    public static HttpOut httpFail5(
            EvidenceVector ports,
            Object statusObj,
            Object codeObj,
            Object categoryObj,
            Object msgObj,
            Object errorsObj
    ) {
        List<FieldViolation> violations = errorsObj instanceof List<?> l ? (List<FieldViolation>) l : List.of();
        return ports.http().fail(
                Values.asInt(statusObj),
                Values.asString(codeObj),
                Values.asString(categoryObj),
                Values.asString(msgObj),
                violations
        );
    }

    private static String inferCategory(int status) {
        if (status == 400) return "CONTRACT";
        if (status == 404) return "NOT_FOUND";
        if (status == 409) return "CONFLICT";
        if (status == 422) return "VALIDATION";
        if (status == 502) return "EXT_FFI";
        if (status == 503) return "FS_IO";
        return "INTERNAL";
    }

    public static Outcome<Object> dbInsert(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object rowObj,
            SchemaDescriptor schema,
            boolean checkArmWired
    ) {
        Map<String, Object> dbRow = toDbRow(Values.asMap(rowObj), schema);
        Outcome<Map<String, Object>> out = ports.db().insert(txOrNull, Values.asString(tableObj), dbRow);
        if (out instanceof Outcome.Err<Map<String, Object>> err) {
            return normalizeDbErr(err, checkArmWired);
        }
        return Outcome.ok(fromDbRow(out.unwrap(), schema));
    }

    public static Outcome<Object> dbGet(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object idObj,
            SchemaDescriptor schema
    ) {
        Outcome<Map<String, Object>> out = ports.db().getById(
                txOrNull, Values.asString(tableObj), Values.asUuid(idObj), false);
        if (out instanceof Outcome.Err<Map<String, Object>> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(fromDbRow(out.unwrap(), schema));
    }

    public static Outcome<Object> dbQueryPage(
            EvidenceVector ports,
            Object tableObj,
            Object filterObj,
            Object orderByOrNull,
            Object pageObj,
            Object sizeObj,
            SchemaDescriptor schema
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        String orderBy = orderByOrNull != null
                ? Values.asString(orderByOrNull)
                : defaultOrderByForSchema(schema);
        Outcome<PageResult<Map<String, Object>>> out = ports.db().queryPage(
                Values.asString(tableObj),
                dbFilter,
                orderBy,
                Values.asInt(pageObj),
                Values.asInt(sizeObj)
        );
        if (out instanceof Outcome.Err<PageResult<Map<String, Object>>> err) {
            return normalizeDbErr(err, true);
        }
        PageResult<Map<String, Object>> pr = out.unwrap();
        List<Map<String, Object>> projected = new ArrayList<>(pr.items().size());
        for (Map<String, Object> rawRow : pr.items()) {
            projected.add(fromDbRow(rawRow, schema));
        }
        return Outcome.ok(new PageResult<>(projected, pr.page(), pr.size(), pr.totalItems(), pr.totalPages()));
    }

    public static Outcome<Object> dbUpdateOptimistic(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object idObj,
            Object expectedVerObj,
            Object rowObj,
            SchemaDescriptor schema,
            boolean checkArmWired
    ) {
        Map<String, Object> dbCols = toDbRow(Values.asMap(rowObj), null);
        Outcome<Map<String, Object>> out = ports.db().updateOptimistic(
                txOrNull,
                Values.asString(tableObj),
                Values.asUuid(idObj),
                Values.asInt(expectedVerObj),
                dbCols
        );
        if (out instanceof Outcome.Err<Map<String, Object>> err) {
            if ("VersionConflict".equals(err.variant())) {
                Object actual = err.fields().get("actual");
                int actualInt = actual == null ? 0 : Values.asInt(actual);
                return Outcome.err("Conflict", Map.of("actualVer", Integer.valueOf(actualInt)), err.causeMeta());
            }
            return normalizeDbErr(err, checkArmWired);
        }
        return Outcome.ok(fromDbRow(out.unwrap(), schema));
    }

    public static Outcome<Object> dbGetBy(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object fieldObj,
            Object valObj,
            SchemaDescriptor schema
    ) {
        String col = camelToSnake(Values.asString(fieldObj));
        Outcome<Map<String, Object>> out = ports.db().getBy(txOrNull, Values.asString(tableObj), col, valObj);
        if (out instanceof Outcome.Err<Map<String, Object>> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(fromDbRow(out.unwrap(), schema));
    }

    public static Outcome<Object> dbQueryList(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object filterObj,
            Object orderByObj,
            SchemaDescriptor schema
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        String orderBy = orderByObj != null ? Values.asString(orderByObj) : defaultOrderByForSchema(schema);
        Outcome<List<Map<String, Object>>> out = ports.db().queryList(
                txOrNull, Values.asString(tableObj), dbFilter, orderBy);
        if (out instanceof Outcome.Err<List<Map<String, Object>>> err) {
            return normalizeDbErr(err, true);
        }
        List<Map<String, Object>> rawRows = out.unwrap();
        List<Map<String, Object>> projected = new ArrayList<>(rawRows.size());
        for (Map<String, Object> r : rawRows) {
            projected.add(fromDbRow(r, schema));
        }
        return Outcome.ok(Collections.unmodifiableList(projected));
    }

    public static Outcome<Object> dbUpdateBy(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object idObj,
            Object patchObj,
            SchemaDescriptor schema,
            boolean checkArmWired
    ) {
        Map<String, Object> dbCols = toDbRow(Values.asMap(patchObj), null);
        Outcome<Map<String, Object>> out = ports.db().updateBy(
                txOrNull, Values.asString(tableObj), Values.asUuid(idObj), dbCols);
        if (out instanceof Outcome.Err<Map<String, Object>> err) {
            return normalizeDbErr(err, checkArmWired);
        }
        return Outcome.ok(fromDbRow(out.unwrap(), schema));
    }

    public static Outcome<Object> dbDeleteById(
            EvidenceVector ports,
            Object tableObj,
            Object idObj,
            boolean fkArmWired
    ) {
        return dbDeleteById(ports, null, tableObj, idObj, fkArmWired);
    }

    public static Outcome<Object> dbDeleteById(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object idObj,
            boolean fkArmWired
    ) {
        Outcome<Boolean> out = ports.db().deleteById(txOrNull, Values.asString(tableObj), Values.asUuid(idObj));
        if (out instanceof Outcome.Err<Boolean> err) {
            if ("FkConflict".equals(err.variant()) && !fkArmWired) {
                return Outcome.err("DbIo", Map.of("msg", "Foreign key constraint conflict"), err.causeMeta());
            }
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(Unit.INSTANCE);
    }

    public static Outcome<Object> dbDeleteBy(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object filterObj,
            boolean fkArmWired
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        Outcome<Integer> out = ports.db().deleteBy(txOrNull, Values.asString(tableObj), dbFilter);
        if (out instanceof Outcome.Err<Integer> err) {
            if ("FkConflict".equals(err.variant()) && !fkArmWired) {
                return Outcome.err("DbIo", Map.of("msg", "Foreign key constraint conflict"), err.causeMeta());
            }
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbLink(
            EvidenceVector ports,
            Object txOrNull,
            Object joinTableObj,
            Object leftColObj,
            Object leftIdObj,
            Object rightColObj,
            Object rightValObj
    ) {
        Outcome<Boolean> out = ports.db().link(
                txOrNull,
                Values.asString(joinTableObj),
                camelToSnake(Values.asString(leftColObj)),
                leftIdObj,
                camelToSnake(Values.asString(rightColObj)),
                rightValObj
        );
        if (out instanceof Outcome.Err<Boolean> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbUnlink(
            EvidenceVector ports,
            Object txOrNull,
            Object joinTableObj,
            Object leftColObj,
            Object leftIdObj,
            Object rightColObj,
            Object rightValObj
    ) {
        Outcome<Boolean> out = ports.db().unlink(
                txOrNull,
                Values.asString(joinTableObj),
                camelToSnake(Values.asString(leftColObj)),
                leftIdObj,
                camelToSnake(Values.asString(rightColObj)),
                rightValObj
        );
        if (out instanceof Outcome.Err<Boolean> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbExists(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object filterObj
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        Outcome<Boolean> out = ports.db().exists(txOrNull, Values.asString(tableObj), dbFilter);
        if (out instanceof Outcome.Err<Boolean> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbCount(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object filterObj
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        Outcome<Integer> out = ports.db().count(txOrNull, Values.asString(tableObj), dbFilter);
        if (out instanceof Outcome.Err<Integer> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbSumInt(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object colObj,
            Object filterObj
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        Outcome<Integer> out = ports.db().sumInt(
                txOrNull, Values.asString(tableObj), camelToSnake(Values.asString(colObj)), dbFilter);
        if (out instanceof Outcome.Err<Integer> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbSumDec(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object colObj,
            Object filterObj
    ) {
        Map<String, Object> dbFilter = toDbRow(Values.asMap(filterObj), null);
        Outcome<BigDecimal> out = ports.db().sumDec(
                txOrNull, Values.asString(tableObj), camelToSnake(Values.asString(colObj)), dbFilter);
        if (out instanceof Outcome.Err<BigDecimal> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbUpsert(
            EvidenceVector ports,
            Object txOrNull,
            Object tableObj,
            Object conflictColObj,
            Object rowObj,
            SchemaDescriptor schema,
            boolean checkArmWired
    ) {
        Map<String, Object> dbRow = toDbRow(Values.asMap(rowObj), schema);
        Outcome<Map<String, Object>> out = ports.db().upsert(
                txOrNull,
                Values.asString(tableObj),
                camelToSnake(Values.asString(conflictColObj)),
                dbRow
        );
        if (out instanceof Outcome.Err<Map<String, Object>> err) {
            return normalizeDbErr(err, checkArmWired);
        }
        return Outcome.ok(fromDbRow(out.unwrap(), schema));
    }

    public static Outcome<Object> dbDistinctStrings(
            EvidenceVector ports,
            Object tableObj,
            Object colObj
    ) {
        Outcome<List<String>> out = ports.db().distinctStrings(
                Values.asString(tableObj), camelToSnake(Values.asString(colObj)));
        if (out instanceof Outcome.Err<List<String>> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Object dbContainsOpt(Object optVal) {
        if (optVal instanceof Opt.Some<?> s && s.value() != null) {
            return new DbFilterPredicate.ContainsTag(Values.asString(s.value()));
        }
        return Opt.none();
    }

    public static Object dbFavoritedByOpt(Object optUsername) {
        if (optUsername instanceof Opt.Some<?> s && s.value() != null) {
            return new DbFilterPredicate.FavoritedByUsername(Values.asString(s.value()));
        }
        return Opt.none();
    }

    public static Object dbFollowedBy(Object followerId) {
        return new DbFilterPredicate.FollowedByUser(Values.asUuid(followerId));
    }

    public static Outcome<Object> dbTxBegin(EvidenceVector ports) {
        Outcome<TxHandle> out = ports.db().txBegin();
        if (out instanceof Outcome.Err<TxHandle> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    public static Outcome<Object> dbTxCommit(EvidenceVector ports, Object txObj) {
        Outcome<Boolean> out = ports.db().txCommit((TxHandle) txObj);
        if (out instanceof Outcome.Err<Boolean> err) {
            return normalizeDbErr(err, true);
        }
        return Outcome.ok(out.unwrap());
    }

    private static Outcome<Object> normalizeDbErr(Outcome.Err<?> err, boolean checkArmWired) {
        if ("Check".equals(err.variant()) && !checkArmWired) {
            return Outcome.err("DbIo", Map.of("msg", "Database check constraint violation"), err.causeMeta());
        }
        return err.retype();
    }

    public static Outcome<Object> fsWriteAtomic(EvidenceVector ports, Object fileNameObj, Object dataObj) {
        byte[] bytes;
        if (dataObj instanceof byte[] b) {
            bytes = b;
        } else if (dataObj instanceof Map<?, ?> || dataObj instanceof List<?>) {
            bytes = StrictJsonCodec.writeBytes(dataObj);
        } else {
            bytes = Values.utf8Bytes(Values.asString(dataObj));
        }
        Outcome<FsWriteResult> out = ports.fs().writeAtomic(Values.asString(fileNameObj), bytes);
        if (out instanceof Outcome.Err<FsWriteResult> err) {
            Object errno = err.fields().get("errno");
            Object reason = err.fields().get("reason");
            return Outcome.err(
                    "FsIo",
                    Map.of(
                            "errno", errno == null ? "EIO" : String.valueOf(errno),
                            "msg", reason == null ? "Filesystem write failed" : String.valueOf(reason)
                    ),
                    err.causeMeta()
            );
        }
        return Outcome.ok(Integer.valueOf(out.unwrap().bytesWritten()));
    }

    public static byte[] codecToJson(Object dataObj) {
        return StrictJsonCodec.writeBytes(dataObj);
    }

    public static byte[] codecToCsv(Object rowObj, Object colsObj) {
        Map<String, Object> row = Values.asMap(rowObj);
        List<?> cols = Values.asList(colsObj);
        StringBuilder header = new StringBuilder();
        StringBuilder dataRow = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                header.append(',');
                dataRow.append(',');
            }
            String colName = Values.asString(cols.get(i));
            header.append(escapeCsvCell(colName));
            dataRow.append(escapeCsvCell(renderCsvScalar(row.get(colName))));
        }
        String csv = header + "\n" + dataRow + "\n";
        return csv.getBytes(StandardCharsets.UTF_8);
    }

    private static String renderCsvScalar(Object val) {
        if (val instanceof Opt.Some<?> s) {
            val = s.value();
        } else if (val instanceof Opt.None<?>) {
            return "";
        }
        if (val == null) {
            return "";
        }
        if (val instanceof BigDecimal bd) {
            return bd.stripTrailingZeros().toPlainString();
        }
        return val.toString();
    }

    private static String escapeCsvCell(String s) {
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    public static byte[] codecToMarkdown(Object docObj) {
        Map<String, Object> doc = Values.asMap(docObj);
        String slug = renderCsvScalar(doc.get("slug"));
        String title = renderCsvScalar(doc.get("title"));
        String description = renderCsvScalar(doc.get("description"));
        String body = renderCsvScalar(doc.get("body"));
        String author = renderCsvScalar(doc.get("authorUsername"));
        String readMins = renderCsvScalar(doc.get("readingTimeMinutes"));
        if (readMins.isEmpty()) {
            readMins = "1";
        }
        String locked = renderCsvScalar(doc.get("locked"));
        if (locked.isEmpty()) {
            locked = "false";
        }
        String exportedAt = renderCsvScalar(doc.get("exportedAt"));
        List<String> sortedTags = new ArrayList<>();
        Object rawTags = doc.get("tagList");
        if (rawTags instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    sortedTags.add(item.toString());
                }
            }
        }
        Collections.sort(sortedTags);
        StringBuilder tagsJoined = new StringBuilder();
        for (int i = 0; i < sortedTags.size(); i++) {
            if (i > 0) {
                tagsJoined.append(", ");
            }
            tagsJoined.append(sortedTags.get(i));
        }
        String md = "---\n"
                + "slug: " + slug + "\n"
                + "title: " + title + "\n"
                + "author: " + author + "\n"
                + "readingTimeMinutes: " + readMins + "\n"
                + "locked: " + locked + "\n"
                + "tags: [" + tagsJoined + "]\n"
                + "exportedAt: " + exportedAt + "\n"
                + "---\n\n"
                + "# " + title + "\n\n"
                + "> " + description + "\n\n"
                + body + "\n";
        return md.getBytes(StandardCharsets.UTF_8);
    }

    public static String strSlugify(Object textObj) {
        String raw = Values.asString(textObj).trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(raw.length());
        boolean lastDash = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                lastDash = false;
            } else if (!lastDash && sb.length() > 0) {
                sb.append('-');
                lastDash = true;
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') {
            sb.setLength(sb.length() - 1);
        }
        return sb.isEmpty() ? "article" : sb.toString();
    }

    public static Integer strReadingTimeMinutes(Object bodyObj) {
        String trimmed = Values.asString(bodyObj).trim();
        if (trimmed.isEmpty()) {
            return Integer.valueOf(1);
        }
        int words = trimmed.split("\\s+").length;
        int mins = (words + 199) / 200;
        return Integer.valueOf(mins < 1 ? 1 : mins);
    }

    public static String strLower(Object textObj) {
        return Values.asString(textObj).toLowerCase(Locale.ROOT);
    }

    public static String strTrim(Object textObj) {
        return Values.asString(textObj).trim();
    }

    public static String hashSha256Hex(EvidenceVector ports, Object dataObj) {
        byte[] bytes;
        if (dataObj instanceof byte[] b) {
            bytes = b;
        } else if (dataObj instanceof Map<?, ?> || dataObj instanceof List<?>) {
            bytes = StrictJsonCodec.writeBytes(dataObj);
        } else {
            bytes = Values.utf8Bytes(Values.asString(dataObj));
        }
        return ports.hash().sha256Hex(bytes);
    }

    public static Outcome<Object> extCall(
            EvidenceVector ports,
            String portName,
            String opName,
            Object[] args,
            boolean expectOpt
    ) {
        Outcome<Opt<Object>> out = ports.ext(portName).call(opName, Arrays.asList(args));
        if (out instanceof Outcome.Err<Opt<Object>> err) {
            return err.retype();
        }
        Opt<Object> opt = out.unwrap();
        if (expectOpt) {
            return Outcome.ok(opt);
        }
        if (opt instanceof Opt.Some<Object> s) {
            return Outcome.ok(s.value());
        }
        return Outcome.err("ExtErr", Map.of("kind", "NullReturn", "msg", "Foreign operation returned null"));
    }

    public static Map<String, Object> toDbRow(Map<String, Object> recordMap, SchemaDescriptor schema) {
        Map<String, Object> dbRow = new LinkedHashMap<>(recordMap.size() + 2);
        for (Map.Entry<String, Object> e : recordMap.entrySet()) {
            dbRow.put(camelToSnake(e.getKey()), e.getValue());
        }
        if (schema != null) {
            for (FieldDescriptor fd : schema.fields()) {
                String col = camelToSnake(fd.name());
                if (!dbRow.containsKey(col)) {
                    if (fd.defaultValue() != null) {
                        dbRow.put(col, fd.defaultValue());
                    } else if (fd.kind() == FieldKind.OPT) {
                        dbRow.put(col, Opt.none());
                    }
                }
            }
        }
        return Collections.unmodifiableMap(dbRow);
    }

    public static Map<String, Object> fromDbRow(Map<String, Object> dbRow, SchemaDescriptor schema) {
        if (schema == null || schema.fields().isEmpty()) {
            return dbRow;
        }
        Map<String, Object> out = new LinkedHashMap<>(schema.fields().size());
        for (FieldDescriptor fd : schema.fields()) {
            String camel = fd.name();
            String snake = camelToSnake(camel);
            String lower = camel.toLowerCase(Locale.ROOT);

            Object raw;
            if (dbRow.containsKey(snake)) {
                raw = dbRow.get(snake);
            } else if (dbRow.containsKey(lower)) {
                raw = dbRow.get(lower);
            } else {
                raw = dbRow.get(camel);
            }

            if (fd.kind() == FieldKind.OPT) {
                if (raw instanceof Opt<?> opt) {
                    out.put(camel, opt);
                } else if (raw == null) {
                    out.put(camel, Opt.none());
                } else {
                    out.put(camel, Opt.some(coerceScalar(raw, fd.elementDescriptor())));
                }
            } else if (raw == null && fd.defaultValue() != null) {
                out.put(camel, fd.defaultValue());
            } else {
                out.put(camel, coerceScalar(raw, fd));
            }
        }
        java.util.Set<String> internalFields = null;
        for (FieldDescriptor fd : schema.fields()) {
            if (fd.internal()) {
                if (internalFields == null) {
                    internalFields = new java.util.LinkedHashSet<>();
                }
                internalFields.add(fd.name());
            }
        }
        if (internalFields != null && !internalFields.isEmpty()) {
            return new RosettaRecord(out, internalFields);
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object coerceScalar(Object raw, FieldDescriptor fd) {
        if (raw == null || fd == null) {
            return raw;
        }
        FieldKind kind = fd.kind();
        if (kind == FieldKind.UUID) {
            return Values.asUuid(raw);
        }
        if (kind == FieldKind.TIME) {
            return Values.asTime(raw);
        }
        if (kind == FieldKind.DATE) {
            return Values.asString(raw);
        }
        if (kind == FieldKind.INT) {
            return Integer.valueOf(Values.asInt(raw));
        }
        if (kind == FieldKind.DEC) {
            return Values.asDec(raw);
        }
        if (kind == FieldKind.BOOL) {
            return Boolean.valueOf(Values.asBool(raw));
        }
        if (kind == FieldKind.STR || kind == FieldKind.ENUM) {
            return Values.asString(raw);
        }
        if (kind == FieldKind.LIST) {
            if (raw instanceof List<?> list) {
                List<Object> out = new ArrayList<>(list.size());
                for (Object el : list) {
                    out.add(coerceScalar(el, fd.elementDescriptor()));
                }
                return Collections.unmodifiableList(out);
            }
            if (raw instanceof String s) {
                String trimmed = s.trim();
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    try {
                        JsonNode arr = StrictJsonCodec.readTree(trimmed);
                        if (arr != null && arr.isArray()) {
                            List<Object> out = new ArrayList<>(arr.size());
                            for (JsonNode item : arr) {
                                out.add(item.isTextual() ? item.textValue() : item.asText());
                            }
                            return Collections.unmodifiableList(out);
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            return List.of();
        }
        return raw;
    }

    private static String defaultOrderByForSchema(SchemaDescriptor schema) {
        if (schema != null) {
            boolean hasCreated = schema.field("createdAt") != null || schema.field("created_at") != null;
            boolean hasId = schema.field("id") != null;
            if (hasCreated && hasId) {
                return "created_at DESC, id ASC";
            }
            if (hasId) {
                return "id ASC";
            }
            if (!schema.fields().isEmpty()) {
                return camelToSnake(schema.fields().get(0).name()) + " ASC";
            }
        }
        return "id ASC";
    }

    public static String camelToSnake(String ident) {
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

    public static EvidenceVector createProdPorts(
            String ddlSql,
            String[] extNames,
            String[] extCoordinates
    ) {
        ClockPort sysClock = ClockPort.system();
        EvidenceVector.Builder b = EvidenceVector.builder()
                .http(new StandardHttpPort(sysClock))
                .db(JdbcDbPort.fromEnv(ddlSql))
                .fs(NioFsPort.fromEnv())
                .clock(sysClock)
                .id(IdPort.random())
                .hash(HashPort.sha256())
                .auth(new JwtAuthPort(sysClock));
        for (int i = 0; i < extNames.length; i++) {
            b.ext(extNames[i], new DeterministicJsonExtPort(extCoordinates[i]));
        }
        return b.build();
    }

    public static EvidenceVector createTestPurePorts(
            String fixedClockIso,
            long seqSeed,
            SchemaDescriptor[] tableSchemas,
            String[] extNames,
            String[] extCoordinates
    ) {
        ClockPort clock = (fixedClockIso == null || fixedClockIso.isBlank())
                ? FixedClockPort.utc2026()
                : new FixedClockPort(Instant.parse(fixedClockIso));
        MemDbPort memDb = new MemDbPort();
        if (tableSchemas != null) {
            for (SchemaDescriptor sd : tableSchemas) {
                if (sd != null && sd.tableName() != null) {
                    for (FieldDescriptor fd : sd.fields()) {
                        if (fd.uniqueConstraint() != null && !fd.uniqueConstraint().isBlank()) {
                            memDb.addUniqueConstraint(sd.tableName(), camelToSnake(fd.name()), fd.uniqueConstraint());
                        }
                    }
                }
            }
        }
        EvidenceVector.Builder b = EvidenceVector.builder()
                .http(new MemHttpPort(clock))
                .db(memDb)
                .fs(new MemFsPort())
                .clock(clock)
                .id(new SeqUuidPort(seqSeed))
                .hash(JvmSha256Port.INSTANCE)
                .auth(new PureAuthPort(clock));
        for (int i = 0; i < extNames.length; i++) {
            b.ext(extNames[i], new DeterministicJsonExtPort(extCoordinates[i]));
        }
        return b.build();
    }

    public static Object extractCallParam(Object triggerInput, String name, int index) {
        if (triggerInput instanceof Map<?, ?> m) {
            return m.get(name);
        }
        if (triggerInput instanceof Object[] arr && index < arr.length) {
            return arr[index];
        }
        if (triggerInput instanceof List<?> list && index < list.size()) {
            return list.get(index);
        }
        return index == 0 ? triggerInput : null;
    }

    private static final class DeterministicJsonExtPort implements ExtPort {
        private final String coord;

        DeterministicJsonExtPort(String coord) {
            this.coord = coord == null ? "ext:pure" : coord;
        }

        @Override
        public String coordinate() {
            return coord;
        }

        @Override
        public Outcome<Opt<Object>> call(String op, List<Object> args) {
            if (args != null && !args.isEmpty()) {
                Map<String, Object> envelope = new LinkedHashMap<>();
                envelope.put("op", op);
                Iterator<Object> it = args.iterator();
                int idx = 0;
                while (it.hasNext()) {
                    envelope.put("arg" + idx++, it.next());
                }
                return Outcome.ok(Opt.some(StrictJsonCodec.writeString(envelope)));
            }
            return Outcome.ok(Opt.some("{}"));
        }
    }
}
