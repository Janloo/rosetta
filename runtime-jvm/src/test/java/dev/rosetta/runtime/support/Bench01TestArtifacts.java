package dev.rosetta.runtime.support;

import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.FieldDescriptor;
import dev.rosetta.runtime.core.FieldKind;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.SchemaDescriptor;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Values;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.fs.FsWriteResult;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.HttpPort;
import dev.rosetta.runtime.port.http.HttpReq;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Canonical Bench-01 schemas and reference {@link ArtifactInvoker} implementations
 * exercising the exact runtime SPI that {@code :compiler} emits bytecode against.
 */
public final class Bench01TestArtifacts {

    public static final List<String> STATUS_ENUM = List.of("DRAFT", "ACTIVE", "ARCHIVED");
    public static final List<String> EXPORT_FORMAT_ENUM = List.of("JSON");

    public static final SchemaDescriptor ID_PATH_SCHEMA = SchemaDescriptor.builder("RecordIdPath")
            .field(FieldDescriptor.uuid("id", true))
            .build();

    public static final SchemaDescriptor CREATE_REQ_SCHEMA = SchemaDescriptor.builder("CreateRecordRequest")
            .field(FieldDescriptor.str("code", true, 1, 32, "^[A-Za-z0-9._-]+$"))
            .field(FieldDescriptor.str("title", true, 1, 120, ".*\\S.*"))
            .field(FieldDescriptor.dec("amount", true, null, BigDecimal.ZERO))
            .build();

    public static final SchemaDescriptor UPDATE_REQ_SCHEMA = SchemaDescriptor.builder("UpdateRecordRequest")
            .field(FieldDescriptor.str("title", true, 1, 120, ".*\\S.*"))
            .field(FieldDescriptor.dec("amount", true, null, BigDecimal.ZERO))
            .field(FieldDescriptor.enumField("status", true, STATUS_ENUM))
            .field(FieldDescriptor.intField("expectedVersion", true, 1L, null))
            .build();

    public static final SchemaDescriptor LIST_QUERY_SCHEMA = SchemaDescriptor.builder("ListRecordsQuery")
            .field(FieldDescriptor.opt("status", FieldDescriptor.enumField("status", false, STATUS_ENUM)))
            .field(FieldDescriptor.builder("page", FieldKind.INT).required(false).defaultValue(0).minInt(0L).build())
            .field(FieldDescriptor.builder("size", FieldKind.INT).required(false).defaultValue(20).minInt(1L).maxInt(100L).build())
            .build();

    public static final SchemaDescriptor EXPORT_REQ_SCHEMA = SchemaDescriptor.builder("ExportRecordRequest")
            .field(FieldDescriptor.builder("format", FieldKind.ENUM)
                    .required(false)
                    .defaultValue("JSON")
                    .enumValues(EXPORT_FORMAT_ENUM)
                    .build())
            .build();

    private Bench01TestArtifacts() {
    }

    public static ArtifactInvoker createRecord() {
        return (ports, trace, triggerInput) -> {
            HttpPort http = ports.http();
            trace.enterNode("req", 0);
            Outcome<HttpReq> bound = http.bind(triggerInput, null, null, CREATE_REQ_SCHEMA);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindError(http, err);
            }
            HttpReq req = trace.traceNode("req", 0, bound.unwrap());
            Map<String, Object> body = req.bodyMap();

            trace.enterNode("id", 1);
            UUID id = trace.traceNode("id", 1, ports.id().uuid());

            trace.enterNode("now", 2);
            Instant now = trace.traceNode("now", 2, ports.clock().now());

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id.toString());
            row.put("code", body.get("code"));
            row.put("title", body.get("title"));
            row.put("amount", body.get("amount"));
            row.put("status", "DRAFT");
            row.put("version", 1);
            row.put("created_at", now);
            row.put("updated_at", now);
            trace.recordNode("row", 3, row);

            trace.enterNode("ins", 4);
            Outcome<Map<String, Object>> ins = ports.db().insert(null, "records", row);
            if (ins instanceof Outcome.Err<Map<String, Object>> err) {
                return switch (err.variant()) {
                    case "Unique" -> http.fail(409, "DUPLICATE_CODE", "DB_CONSTRAINT", "Record code already exists", List.of());
                    default -> http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Unexpected database error", List.of());
                };
            }
            Map<String, Object> saved = trace.traceNode("ins", 4, ins.unwrap());
            return http.reply(201, toRecordResponse(saved), Map.of("Location", "/records/" + id));
        };
    }

    public static ArtifactInvoker listRecords() {
        return (ports, trace, triggerInput) -> {
            HttpPort http = ports.http();
            trace.enterNode("req", 0);
            Outcome<HttpReq> bound = http.bind(triggerInput, null, LIST_QUERY_SCHEMA, null);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindError(http, err);
            }
            HttpReq req = trace.traceNode("req", 0, bound.unwrap());

            Opt<?> statusFilter = Values.asOpt(req.queryParam("status"));
            int page = Values.asInt(req.queryParam("page"));
            int size = Values.asInt(req.queryParam("size"));

            trace.enterNode("page", 1);
            Outcome<PageResult<Map<String, Object>>> q = ports.db().queryPage(
                    "records",
                    Map.of("status", statusFilter),
                    "created_at DESC, id ASC",
                    page,
                    size
            );
            if (q instanceof Outcome.Err<PageResult<Map<String, Object>>>) {
                return http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Database query failed", List.of());
            }
            PageResult<Map<String, Object>> mapped = q.unwrap().mapItems(Bench01TestArtifacts::toRecordResponse);
            return http.reply(200, mapped);
        };
    }

    public static ArtifactInvoker getRecordById() {
        return (ports, trace, triggerInput) -> {
            HttpPort http = ports.http();
            trace.enterNode("req", 0);
            Outcome<HttpReq> bound = http.bind(triggerInput, ID_PATH_SCHEMA, null, null);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindError(http, err);
            }
            HttpReq req = trace.traceNode("req", 0, bound.unwrap());
            UUID id = Values.asUuid(req.pathParam("id"));

            trace.enterNode("get", 1);
            Outcome<Map<String, Object>> found = ports.db().getById(null, "records", id, false);
            if (found instanceof Outcome.Err<Map<String, Object>> err) {
                if ("NotFound".equals(err.variant())) {
                    return http.fail(404, "RECORD_NOT_FOUND", "NOT_FOUND", "Record not found", List.of());
                }
                return http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Database read failed", List.of());
            }
            return http.reply(200, toRecordResponse(found.unwrap()));
        };
    }

    public static ArtifactInvoker updateRecord() {
        return (ports, trace, triggerInput) -> {
            HttpPort http = ports.http();
            trace.enterNode("req", 0);
            Outcome<HttpReq> bound = http.bind(triggerInput, ID_PATH_SCHEMA, null, UPDATE_REQ_SCHEMA);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindError(http, err);
            }
            HttpReq req = trace.traceNode("req", 0, bound.unwrap());
            UUID id = Values.asUuid(req.pathParam("id"));
            Map<String, Object> body = req.bodyMap();
            int expectedVersion = Values.asInt(body.get("expectedVersion"));

            trace.enterNode("now", 1);
            Instant now = trace.traceNode("now", 1, ports.clock().now());

            trace.enterNode("tx", 2);
            Outcome<TxHandle> txOut = ports.db().txBegin();
            if (txOut instanceof Outcome.Err<TxHandle>) {
                return http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Could not begin transaction", List.of());
            }
            TxHandle tx = txOut.unwrap();
            try {
                Map<String, Object> cols = new LinkedHashMap<>();
                cols.put("title", body.get("title"));
                cols.put("amount", body.get("amount"));
                cols.put("status", body.get("status"));
                cols.put("updated_at", now);

                trace.enterNode("upd", 3);
                Outcome<Map<String, Object>> upd = ports.db().updateOptimistic(tx, "records", id, expectedVersion, cols);
                if (upd instanceof Outcome.Err<Map<String, Object>> err) {
                    return switch (err.variant()) {
                        case "NotFound" -> http.fail(404, "RECORD_NOT_FOUND", "NOT_FOUND", "Record not found", List.of());
                        case "VersionConflict" -> http.fail(409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "Optimistic lock conflict", List.of());
                        default -> http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Database update failed", List.of());
                    };
                }
                trace.enterNode("commit", 4);
                Outcome<Boolean> committed = ports.db().txCommit(tx);
                if (committed.isErr()) {
                    return http.fail(409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "Transaction commit conflict", List.of());
                }
                return http.reply(200, toRecordResponse(upd.unwrap()));
            } finally {
                ports.db().txRollbackQuietly(tx);
            }
        };
    }

    public static ArtifactInvoker deleteRecord() {
        return (ports, trace, triggerInput) -> {
            HttpPort http = ports.http();
            trace.enterNode("req", 0);
            Outcome<HttpReq> bound = http.bind(triggerInput, ID_PATH_SCHEMA, null, null);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindError(http, err);
            }
            HttpReq req = trace.traceNode("req", 0, bound.unwrap());
            UUID id = Values.asUuid(req.pathParam("id"));

            trace.enterNode("del", 1);
            Outcome<Boolean> del = ports.db().deleteById("records", id);
            if (del instanceof Outcome.Err<Boolean> err) {
                if ("NotFound".equals(err.variant())) {
                    return http.fail(404, "RECORD_NOT_FOUND", "NOT_FOUND", "Record not found", List.of());
                }
                return http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Delete failed", List.of());
            }
            return http.empty(204);
        };
    }

    public static ArtifactInvoker exportRecord() {
        return (ports, trace, triggerInput) -> {
            HttpPort http = ports.http();
            trace.enterNode("req", 0);
            Outcome<HttpReq> bound = http.bindOpt(triggerInput, ID_PATH_SCHEMA, null, EXPORT_REQ_SCHEMA);
            if (bound instanceof Outcome.Err<HttpReq> err) {
                return mapHttpBindError(http, err);
            }
            HttpReq req = trace.traceNode("req", 0, bound.unwrap());
            UUID id = Values.asUuid(req.pathParam("id"));
            String format = Values.asString(req.bodyMap().get("format"));

            trace.enterNode("get", 1);
            Outcome<Map<String, Object>> found = ports.db().getById(null, "records", id, false);
            if (found instanceof Outcome.Err<Map<String, Object>> err) {
                if ("NotFound".equals(err.variant())) {
                    return http.fail(404, "RECORD_NOT_FOUND", "NOT_FOUND", "Record not found", List.of());
                }
                return http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Database read failed", List.of());
            }

            trace.enterNode("now", 2);
            Instant exportedAt = trace.traceNode("now", 2, ports.clock().now());

            Map<String, Object> fileDoc = new LinkedHashMap<>(toRecordResponse(found.unwrap()));
            fileDoc.put("exportedAt", exportedAt);
            byte[] jsonBytes = StrictJsonCodec.writeBytes(fileDoc);
            String fileName = "record-" + id + ".json";

            trace.enterNode("fsWrite", 3);
            Outcome<FsWriteResult> writeOut = ports.fs().writeAtomic(fileName, jsonBytes);
            if (writeOut instanceof Outcome.Err<FsWriteResult>) {
                return http.fail(503, "EXPORT_IO_FAILURE", "FS_IO", "Failed exporting record file", List.of());
            }
            FsWriteResult wr = writeOut.unwrap();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("recordId", id.toString());
            resp.put("format", format);
            resp.put("fileName", wr.fileName());
            resp.put("bytesWritten", wr.bytesWritten());
            resp.put("exportedAt", exportedAt);
            return http.reply(200, resp);
        };
    }

    @SuppressWarnings("unchecked")
    public static HttpOut mapHttpBindError(HttpPort http, Outcome.Err<?> err) {
        return switch (err.variant()) {
            case "PathTypeErr", "QueryTypeErr", "MalformedBody" ->
                    http.fail(400, "BAD_REQUEST", "CONTRACT", "Malformed or invalid HTTP input", List.of());
            case "ValidationErr" -> {
                List<FieldViolation> violations = (List<FieldViolation>) err.field("violations");
                yield http.fail(422, "VALIDATION_ERROR", "VALIDATION", "Validation failed", violations);
            }
            default -> http.fail(400, "BAD_REQUEST", "CONTRACT", "Invalid HTTP request", List.of());
        };
    }

    public static Map<String, Object> toRecordResponse(Map<String, Object> dbRow) {
        Map<String, Object> out = new LinkedHashMap<>(8);
        out.put("id", String.valueOf(dbRow.get("id")));
        out.put("code", dbRow.get("code"));
        out.put("title", dbRow.get("title"));
        out.put("amount", dbRow.get("amount"));
        out.put("status", dbRow.get("status"));
        out.put("version", Values.asInt(dbRow.get("version")));
        out.put("createdAt", dbRow.get("created_at"));
        out.put("updatedAt", dbRow.get("updated_at"));
        return out;
    }
}
