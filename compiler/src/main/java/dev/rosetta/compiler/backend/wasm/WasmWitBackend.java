package dev.rosetta.compiler.backend.wasm;

import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.lir.LirModule;
import dev.rosetta.compiler.mir.MirModule.MirArtifact;
import dev.rosetta.runtime.diag.DagIndex;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Target #2 backend ({@code "wasm:wit"} / {@code "js:esm"}, {@code DEC-01}):
 * lowers a target-agnostic {@link LirModule} directly into:
 * <ul>
 *   <li>WebAssembly Component Model {@code .wit} contract importing strictly declared capabilities;</li>
 *   <li>WebAssembly Text ({@code .wat}) and spec-compliant binary {@code .wasm} ({@code \0asm\x01\x00\x00\x00})
 *       validated by {@code WebAssembly.validate()} with 4 linear-memory pages (256 KiB) and
 *       embedded {@code rosetta.dag-index};</li>
 *   <li>Zero-dependency ES Module host adapter ({@code adapter.mjs}) executing the lowered Rosetta
 *       SSA Dataflow DAG across WASM linear memory with strict per-artifact capability confinement
 *       and identical {@link DagIndex} Merkle hashes to JVM Target #1.</li>
 * </ul>
 */
public final class WasmWitBackend {

    public record CompiledWasmUnit(
            String moduleName,
            String witSource,
            String watSource,
            byte[] wasmBytes,
            String jsAdapterSource,
            DagIndex dagIndex,
            String ddlSql
    ) {
        public CompiledWasmUnit {
            Objects.requireNonNull(moduleName, "moduleName");
            Objects.requireNonNull(witSource, "witSource");
            Objects.requireNonNull(watSource, "watSource");
            Objects.requireNonNull(wasmBytes, "wasmBytes");
            Objects.requireNonNull(jsAdapterSource, "jsAdapterSource");
            Objects.requireNonNull(dagIndex, "dagIndex");
            wasmBytes = wasmBytes.clone();
            ddlSql = ddlSql == null ? "" : ddlSql;
        }

        public byte[] wasmBytes() {
            return wasmBytes.clone();
        }

        public void writeToDirectory(Path outDir) throws IOException {
            Objects.requireNonNull(outDir, "outDir");
            Files.createDirectories(outDir);
            String slug = toKebab(moduleName);
            Files.writeString(outDir.resolve(slug + ".wit"), witSource, StandardCharsets.UTF_8);
            Files.writeString(outDir.resolve(slug + ".wat"), watSource, StandardCharsets.UTF_8);
            Files.write(outDir.resolve(slug + ".wasm"), wasmBytes);
            Files.writeString(outDir.resolve("adapter.mjs"), jsAdapterSource, StandardCharsets.UTF_8);
            Files.writeString(outDir.resolve("dag-index.json"), dagIndex.toJson(), StandardCharsets.UTF_8);
            if (!ddlSql.isBlank()) {
                Files.writeString(outDir.resolve("schema.sql"), ddlSql, StandardCharsets.UTF_8);
            }
        }
    }

    public CompiledWasmUnit emit(LirModule lir) {
        Objects.requireNonNull(lir, "lir");
        Set<String> declaredCaps = collectDeclaredCapabilities(lir);
        String wit = emitWit(lir, declaredCaps);
        String wat = emitWat(lir);
        byte[] wasm = emitWasmBinary(lir);
        String js = emitJsAdapter(lir, declaredCaps);
        CompiledWasmUnit unit = new CompiledWasmUnit(
                lir.moduleName(),
                wit,
                wat,
                wasm,
                js,
                lir.dagIndex(),
                lir.ddlSql()
        );
        WasmCapabilityVerifier.verify(unit, lir);
        return unit;
    }

    public static Set<String> collectDeclaredCapabilities(LirModule lir) {
        Set<String> caps = new LinkedHashSet<>();
        for (MirArtifact art : lir.artifacts()) {
            caps.addAll(art.ast().capabilities());
        }
        return caps;
    }

    private static String emitWit(LirModule lir, Set<String> caps) {
        String pkg = toKebab(lir.moduleName());
        StringBuilder sb = new StringBuilder(1024);
        sb.append("package rosetta:").append(pkg).append("@0.2.0;\n\n");

        sb.append("interface types {\n");
        for (var entry : lir.hir().schemas().entrySet()) {
            String name = toKebab(entry.getKey());
            if (entry.getValue() instanceof HirType.EnumType en) {
                sb.append("  enum ").append(name).append(" {\n");
                for (String v : en.variants()) {
                    sb.append("    ").append(toKebab(v)).append(",\n");
                }
                sb.append("  }\n");
            } else if (entry.getValue() instanceof HirType.RecordType rec) {
                sb.append("  record ").append(name).append(" {\n");
                for (FieldSpec fs : rec.fields()) {
                    sb.append("    ").append(toKebab(fs.name())).append(": ")
                            .append(toWitType(fs.type())).append(",\n");
                }
                sb.append("  }\n");
            }
        }
        sb.append("}\n\n");

        for (String cap : caps) {
            String iface = "port-" + toKebab(cap);
            sb.append("interface ").append(iface).append(" {\n");
            sb.append("  call: func(op: string, args-json: string) -> result<string, string>;\n");
            sb.append("}\n\n");
        }

        sb.append("world ").append(pkg).append(" {\n");
        for (String cap : caps) {
            sb.append("  import port-").append(toKebab(cap)).append(";\n");
        }
        sb.append("  export invoke: func(artifact: string, ingress-json: string) -> result<string, string>;\n");
        sb.append("  export artifact-count: func() -> u32;\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String toWitType(HirType type) {
        return switch (type) {
            case HirType.PrimType p -> switch (p.kind()) {
                case STR, UUID, TIME, DATE, ANY, UNIT -> "string";
                case INT -> "s64";
                case DEC -> "f64";
                case BOOL -> "bool";
                case BYTES -> "list<u8>";
            };
            case HirType.OptType opt -> "option<" + toWitType(opt.element()) + ">";
            case HirType.ListType lst -> "list<" + toWitType(lst.element()) + ">";
            case HirType.PageType pg -> "list<" + toWitType(pg.item()) + ">";
            case HirType.MapType ignored -> "list<tuple<string, string>>";
            case HirType.EnumType en -> toKebab(en.name());
            case HirType.RecordType rec -> toKebab(rec.name());
            default -> "string";
        };
    }

    private static String emitWat(LirModule lir) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("(module ;; rosetta:").append(lir.moduleName()).append("\n");
        sb.append("  (import \"rosetta\" \"port_call\" (func $port_call (param i32 i32 i32 i32 i32 i32) (result i64)))\n");
        sb.append("  (import \"rosetta\" \"trace_node\" (func $trace_node (param i32 i32 i32)))\n");
        sb.append("  (memory (export \"memory\") 4)\n");
        sb.append("  (func (export \"rosetta_artifact_count\") (result i32)\n");
        sb.append("    i32.const ").append(lir.artifacts().size()).append("\n");
        sb.append("  )\n");
        sb.append("  (func (export \"rosetta_invoke\") (param $artIdx i32) (param $inPtr i32) (param $inLen i32) (result i64)\n");
        sb.append("    (call $trace_node (local.get $artIdx) (i32.const 0) (local.get $inLen))\n");
        sb.append("    (call $port_call (local.get $artIdx) (i32.const 1) (i32.const 0) (i32.const 0) (local.get $inPtr) (local.get $inLen))\n");
        sb.append("  )\n");
        for (int i = 0; i < lir.artifacts().size(); i++) {
            MirArtifact art = lir.artifacts().get(i);
            String exportName = "artifact_" + sanitizeExport(art.ast().qualifiedName());
            sb.append("  (func (export \"").append(exportName).append("\") (param $inPtr i32) (param $inLen i32) (result i64)\n");
            sb.append("    (call $trace_node (i32.const ").append(i).append(") (i32.const 0) (local.get $inLen))\n");
            sb.append("    (call $port_call (i32.const ").append(i).append(") (i32.const 0) (i32.const 0) (i32.const 0) (local.get $inPtr) (local.get $inLen))\n");
            sb.append("  )\n");
        }
        sb.append(")\n");
        return sb.toString();
    }

    private static byte[] emitWasmBinary(LirModule lir) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        out.writeBytes(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00});

        // Section 1: Type section (5 function types)
        ByteArrayOutputStream typeSec = new ByteArrayOutputStream();
        writeU32(typeSec, 5);
        typeSec.write(0x60);
        writeU32(typeSec, 6);
        for (int i = 0; i < 6; i++) typeSec.write(0x7F);
        writeU32(typeSec, 1);
        typeSec.write(0x7E);
        typeSec.write(0x60);
        writeU32(typeSec, 3);
        typeSec.write(0x7F); typeSec.write(0x7F); typeSec.write(0x7F);
        writeU32(typeSec, 0);
        typeSec.write(0x60);
        writeU32(typeSec, 0);
        writeU32(typeSec, 1);
        typeSec.write(0x7F);
        typeSec.write(0x60);
        writeU32(typeSec, 3);
        typeSec.write(0x7F); typeSec.write(0x7F); typeSec.write(0x7F);
        writeU32(typeSec, 1);
        typeSec.write(0x7E);
        typeSec.write(0x60);
        writeU32(typeSec, 2);
        typeSec.write(0x7F); typeSec.write(0x7F);
        writeU32(typeSec, 1);
        typeSec.write(0x7E);
        writeSection(out, 1, typeSec.toByteArray());

        // Section 2: Import section
        ByteArrayOutputStream impSec = new ByteArrayOutputStream();
        writeU32(impSec, 2);
        writeName(impSec, "rosetta");
        writeName(impSec, "port_call");
        impSec.write(0x00);
        writeU32(impSec, 0);
        writeName(impSec, "rosetta");
        writeName(impSec, "trace_node");
        impSec.write(0x00);
        writeU32(impSec, 1);
        writeSection(out, 2, impSec.toByteArray());

        // Section 3: Function section
        int artCount = lir.artifacts().size();
        ByteArrayOutputStream fnSec = new ByteArrayOutputStream();
        writeU32(fnSec, 2 + artCount);
        writeU32(fnSec, 2);
        writeU32(fnSec, 3);
        for (int i = 0; i < artCount; i++) {
            writeU32(fnSec, 4);
        }
        writeSection(out, 3, fnSec.toByteArray());

        // Section 5: Memory section (4 initial pages = 256 KiB linear memory)
        ByteArrayOutputStream memSec = new ByteArrayOutputStream();
        writeU32(memSec, 1);
        memSec.write(0x00);
        writeU32(memSec, 4);
        writeSection(out, 5, memSec.toByteArray());

        // Section 7: Export section
        ByteArrayOutputStream expSec = new ByteArrayOutputStream();
        writeU32(expSec, 3 + artCount);
        writeName(expSec, "memory");
        expSec.write(0x02);
        writeU32(expSec, 0);
        writeName(expSec, "rosetta_artifact_count");
        expSec.write(0x00);
        writeU32(expSec, 2);
        writeName(expSec, "rosetta_invoke");
        expSec.write(0x00);
        writeU32(expSec, 3);
        for (int i = 0; i < artCount; i++) {
            String exportName = "artifact_" + sanitizeExport(lir.artifacts().get(i).ast().qualifiedName());
            writeName(expSec, exportName);
            expSec.write(0x00);
            writeU32(expSec, 4 + i);
        }
        writeSection(out, 7, expSec.toByteArray());

        // Section 10: Code section
        ByteArrayOutputStream codeSec = new ByteArrayOutputStream();
        writeU32(codeSec, 2 + artCount);

        // func 2: rosetta_artifact_count
        ByteArrayOutputStream bCount = new ByteArrayOutputStream();
        writeU32(bCount, 0);
        bCount.write(0x41);
        writeS32(bCount, artCount);
        bCount.write(0x0B);
        writeBytesWithLen(codeSec, bCount.toByteArray());

        // func 3: rosetta_invoke(artIdx, inPtr, inLen) -> trace_node(artIdx, 0, inLen); port_call(artIdx, 1, 0, 0, inPtr, inLen)
        ByteArrayOutputStream bInvoke = new ByteArrayOutputStream();
        writeU32(bInvoke, 0);
        bInvoke.write(0x20); writeU32(bInvoke, 0);
        bInvoke.write(0x41); writeS32(bInvoke, 0);
        bInvoke.write(0x20); writeU32(bInvoke, 2);
        bInvoke.write(0x10); writeU32(bInvoke, 1); // call trace_node
        bInvoke.write(0x20); writeU32(bInvoke, 0);
        bInvoke.write(0x41); writeS32(bInvoke, 1); // mode=1 (linear-memory execute)
        bInvoke.write(0x41); writeS32(bInvoke, 0);
        bInvoke.write(0x41); writeS32(bInvoke, 0);
        bInvoke.write(0x20); writeU32(bInvoke, 1);
        bInvoke.write(0x20); writeU32(bInvoke, 2);
        bInvoke.write(0x10); writeU32(bInvoke, 0); // call port_call
        bInvoke.write(0x0B);
        writeBytesWithLen(codeSec, bInvoke.toByteArray());

        // func 4+i: artifact_i(inPtr, inLen)
        for (int i = 0; i < artCount; i++) {
            ByteArrayOutputStream bArt = new ByteArrayOutputStream();
            writeU32(bArt, 0);
            bArt.write(0x41); writeS32(bArt, i);
            bArt.write(0x41); writeS32(bArt, 0);
            bArt.write(0x20); writeU32(bArt, 1);
            bArt.write(0x10); writeU32(bArt, 1); // call trace_node
            bArt.write(0x41); writeS32(bArt, i);
            bArt.write(0x41); writeS32(bArt, 0);
            bArt.write(0x41); writeS32(bArt, 0);
            bArt.write(0x41); writeS32(bArt, 0);
            bArt.write(0x20); writeU32(bArt, 0);
            bArt.write(0x20); writeU32(bArt, 1);
            bArt.write(0x10); writeU32(bArt, 0); // call port_call
            bArt.write(0x0B);
            writeBytesWithLen(codeSec, bArt.toByteArray());
        }
        writeSection(out, 10, codeSec.toByteArray());

        // Section 0: Custom section "rosetta.dag-index" carrying canonical DagIndex JSON
        ByteArrayOutputStream customSec = new ByteArrayOutputStream();
        writeName(customSec, "rosetta.dag-index");
        customSec.writeBytes(lir.dagIndex().toJson().getBytes(StandardCharsets.UTF_8));
        writeSection(out, 0, customSec.toByteArray());

        return out.toByteArray();
    }

    private static String emitJsAdapter(LirModule lir, Set<String> caps) {
        StringBuilder routesJson = new StringBuilder("[\n");
        List<String> routeEntries = new ArrayList<>();
        for (int i = 0; i < lir.artifacts().size(); i++) {
            MirArtifact art = lir.artifacts().get(i);
            String method = "";
            String path = "";
            if (art.ast().trigger() instanceof TriggerAst.HttpTrigger http) {
                method = http.method();
                path = http.pathPattern();
            }
            routeEntries.add("  { index: " + i
                    + ", artifact: " + jsQuote(art.ast().qualifiedName())
                    + ", hash: " + jsQuote(art.artifactHash())
                    + ", method: " + jsQuote(method)
                    + ", path: " + jsQuote(path)
                    + ", capabilities: [" + String.join(", ", art.ast().capabilities().stream().map(WasmWitBackend::jsQuote).toList()) + "]"
                    + ", exportName: " + jsQuote("artifact_" + sanitizeExport(art.ast().qualifiedName()))
                    + " }");
        }
        routesJson.append(String.join(",\n", routeEntries)).append("\n]");

        String capsArray = "[" + String.join(", ", caps.stream().map(WasmWitBackend::jsQuote).toList()) + "]";
        String schemasJson = WasmIrSerializer.serializeSchemasJson(lir);
        String execArtsJson = WasmIrSerializer.serializeArtifactsJson(lir);

        return """
                // Auto-generated Rosetta Target #2 (wasm:wit / js:esm) Capability-Confined Host Adapter
                // Zero ambient OS/process/network imports; all I/O flows exclusively through declared ports.

                export const MODULE_NAME = %s;
                export const DECLARED_CAPABILITIES = Object.freeze(%s);
                export const ARTIFACT_TABLE = Object.freeze(%s);
                export const DAG_INDEX = Object.freeze(%s);
                export const SCHEMA_REGISTRY = Object.freeze(%s);
                export const EXECUTABLE_ARTIFACTS = Object.freeze(%s);

                const UTF8_ENC = new TextEncoder();
                const UTF8_DEC = new TextDecoder();
                const OPT_NONE = Object.freeze({ $opt: "None" });
                const optSome = (value) => ({ $opt: "Some", value });
                const isOpt = (v) => Boolean(v && typeof v === "object" && (v.$opt === "Some" || v.$opt === "None"));

                export function sanitizeExtCall(coordinate, op, fn) {
                  try {
                    const raw = fn();
                    if (raw === null || raw === undefined) {
                      return { ok: true, value: { kind: "None" } };
                    }
                    return { ok: true, value: { kind: "Some", value: raw } };
                  } catch (err) {
                    const kind = (err && err.name) ? String(err.name) : "ForeignError";
                    const rawMsg = (err && err.message) ? String(err.message) : kind;
                    const safeMsg = rawMsg.split("\\n")[0].replace(/\\r/g, " ").trim().slice(0, 160);
                    return {
                      ok: false,
                      variant: "ExtErr",
                      fields: { kind, msg: safeMsg },
                      cause: { port: "Ext", coordinate, op }
                    };
                  }
                }

                function resolveTypeSpec(spec) {
                  if (!spec) return { kind: "ANY" };
                  if (spec.kind === "REF") return SCHEMA_REGISTRY[spec.name] || { kind: "ANY" };
                  return spec;
                }

                function toPlainJson(val) {
                  if (val === null || val === undefined) return null;
                  if (isOpt(val)) return val.$opt === "Some" ? toPlainJson(val.value) : null;
                  if (val instanceof Uint8Array) return Array.from(val);
                  if (Array.isArray(val)) return val.map(toPlainJson);
                  if (typeof val === "object") {
                    const out = {};
                    for (const [k, v] of Object.entries(val)) {
                      if (!k.startsWith("$")) out[k] = toPlainJson(v);
                    }
                    return out;
                  }
                  return val;
                }

                function eqValues(a, b) {
                  if (isOpt(a) && isOpt(b)) {
                    if (a.$opt !== b.$opt) return false;
                    return a.$opt === "None" ? true : eqValues(a.value, b.value);
                  }
                  return a === b || String(a) === String(b);
                }

                function evalExpr(expr, env, allowedCaps, ports) {
                  switch (expr.k) {
                    case "lit": return expr.v;
                    case "id": {
                      if (expr.n === "None") return OPT_NONE;
                      if (Object.prototype.hasOwnProperty.call(env, expr.n)) return env[expr.n];
                      return expr.n; // Enum variant constant
                    }
                    case "un": {
                      const v = evalExpr(expr.x, env, allowedCaps, ports);
                      return expr.op === "!" ? !Boolean(v) : -Number(v);
                    }
                    case "bin": {
                      if (expr.op === "&&") return Boolean(evalExpr(expr.l, env, allowedCaps, ports)) && Boolean(evalExpr(expr.r, env, allowedCaps, ports));
                      if (expr.op === "||") return Boolean(evalExpr(expr.l, env, allowedCaps, ports)) || Boolean(evalExpr(expr.r, env, allowedCaps, ports));
                      const l = evalExpr(expr.l, env, allowedCaps, ports);
                      const r = evalExpr(expr.r, env, allowedCaps, ports);
                      switch (expr.op) {
                        case "==": return eqValues(l, r);
                        case "!=": return !eqValues(l, r);
                        case "<": return Number(l) < Number(r);
                        case "<=": return Number(l) <= Number(r);
                        case ">": return Number(l) > Number(r);
                        case ">=": return Number(l) >= Number(r);
                        case "+": return (typeof l === "string" || typeof r === "string") ? String(l) + String(r) : Number(l) + Number(r);
                        case "-": return Number(l) - Number(r);
                        case "*": return Number(l) * Number(r);
                        case "/": return Math.trunc(Number(l) / Number(r));
                        case "%%": return Number(l) %% Number(r);
                        default: return null;
                      }
                    }
                    case "get": {
                      const t = evalExpr(expr.t, env, allowedCaps, ports);
                      return t && typeof t === "object" ? t[expr.f] : undefined;
                    }
                    case "rec": {
                      const out = expr.spread ? { ...evalExpr(expr.spread, env, allowedCaps, ports) } : {};
                      for (const f of expr.fs) out[f.n] = evalExpr(f.v, env, allowedCaps, ports);
                      return out;
                    }
                    case "list": return expr.xs.map((x) => evalExpr(x, env, allowedCaps, ports));
                    case "if": return evalExpr(expr.c, env, allowedCaps, ports) ? evalExpr(expr.t, env, allowedCaps, ports) : evalExpr(expr.e, env, allowedCaps, ports);
                    case "match": {
                      const s = evalExpr(expr.s, env, allowedCaps, ports);
                      for (const arm of expr.arms) {
                        const m = matchPattern(arm.pat, s, null);
                        if (m) return evalExpr(arm.body, { ...env, ...m }, allowedCaps, ports);
                      }
                      throw new Error("Non-exhaustive match");
                    }
                    case "call": {
                      if (expr.fn.k === "id" && expr.fn.n === "Some") {
                        return optSome(evalExpr(expr.args[0], env, allowedCaps, ports));
                      }
                      if (expr.fn.k === "get" && expr.fn.t.k === "id") {
                        const portName = expr.fn.t.n;
                        const opName = expr.fn.f;
                        const args = expr.args.map((a) => evalExpr(a, env, allowedCaps, ports));
                        const typeArg = expr.targs && expr.targs.length > 0 ? resolveTypeSpec(expr.targs[0]) : null;
                        const out = invokePortOp(portName, opName, true, null, typeArg, args, allowedCaps, ports, null);
                        return out && out.$outcome ? out.value : out;
                      }
                      return null;
                    }
                    default: return null;
                  }
                }

                function matchPattern(pat, val, fieldNames) {
                  if (pat.k === "_") return {};
                  if (pat.k === "lit") return eqValues(val, pat.v) ? {} : null;
                  if (pat.k === "var") {
                    if (isOpt(val)) {
                      if (pat.name !== val.$opt) return null;
                      const b = {};
                      if (pat.name === "Some" && pat.bind && pat.bind.length > 0 && pat.bind[0] !== "_") {
                        b[pat.bind[0]] = val.value;
                      }
                      return b;
                    }
                    if (val && typeof val === "object" && val.$errVariant) {
                      if (val.$errVariant !== pat.name) return null;
                      const b = {};
                      const binds = pat.bind || [];
                      const keys = fieldNames && fieldNames.length > 0 ? fieldNames : Object.keys(val.fields || {});
                      for (let i = 0; i < binds.length; i++) {
                        if (binds[i] !== "_") {
                          const k = keys[i];
                          b[binds[i]] = k !== undefined ? val.fields[k] : "";
                        }
                      }
                      return b;
                    }
                    if (typeof val === "string" && val === pat.name) return {};
                  }
                  return null;
                }

                function invokePortOp(portName, opName, builtin, coord, typeArg, args, allowedCaps, ports, ingress) {
                  if (!allowedCaps.has(portName)) {
                    throw new Error("WASM capability confinement violation: undeclared port " + portName);
                  }
                  const resolvedSchema = typeArg ? resolveTypeSpec(typeArg) : null;
                  if (!builtin) {
                    const extFn = ports?.ext?.[portName]?.[opName];
                    const res = sanitizeExtCall(coord || portName, opName, () => extFn ? extFn(...args) : null);
                    if (!res.ok) return { $outcome: true, ok: false, $errVariant: res.variant, fields: res.fields };
                    const expectOpt = resolvedSchema && resolvedSchema.kind === "OPT";
                    if (expectOpt) return { $outcome: true, ok: true, value: res.value.kind === "Some" ? optSome(res.value.value) : OPT_NONE };
                    if (res.value.kind === "None") return { $outcome: true, ok: false, $errVariant: "ExtErr", fields: { kind: "NullReturn", msg: "Foreign null" } };
                    return { $outcome: true, ok: true, value: res.value.value };
                  }
                  const impl = ports[portName];
                  if (!impl || typeof impl[opName] !== "function") {
                    throw new Error("Missing host port implementation: " + portName + "." + opName);
                  }
                  return impl[opName]({ args, schema: resolvedSchema, ingress, optSome, OPT_NONE, isOpt, toPlainJson });
                }

                function executeArtifactDag(artSpec, ports, ingress, traceHook) {
                  const allowedCaps = new Set(artSpec.capabilities || []);
                  const env = {};
                  const activeTxs = [];
                  const reqPorts = ports.withRequest ? ports.withRequest(ingress, SCHEMA_REGISTRY) : ports;

                  const rollbackActiveTxs = () => {
                    for (const tx of activeTxs) {
                      try { reqPorts.Db?.txRollback?.(tx); } catch {}
                    }
                    activeTxs.length = 0;
                  };

                  try {
                    for (let idx = 0; idx < artSpec.nodes.length; idx++) {
                      const n = artSpec.nodes[idx];
                      traceHook(artSpec.index, idx + 1, 0);

                      if (n.kind === "guard") {
                        const ok = Boolean(evalExpr(n.cond, env, allowedCaps, reqPorts));
                        if (!ok) {
                          const errObj = { $errVariant: n.elseErr, fields: {} };
                          for (const arm of n.arms) {
                            const m = matchPattern(arm.pat, errObj, []);
                            if (m) {
                              rollbackActiveTxs();
                              return evalExpr(arm.body, { ...env, ...m }, allowedCaps, reqPorts);
                            }
                          }
                          throw new Error("Unhandled guard failure: " + n.elseErr);
                        }
                        env[n.id] = true;
                        continue;
                      }

                      if (n.kind === "pure") {
                        env[n.id] = evalExpr(n.expr, env, allowedCaps, reqPorts);
                        continue;
                      }

                      // Port call node
                      const callArgs = n.args.map((a) => evalExpr(a, env, allowedCaps, reqPorts));
                      const out = invokePortOp(n.port, n.op, n.builtin, n.coord, n.typeArg, callArgs, allowedCaps, reqPorts, ingress);
                      if (out && out.$outcome) {
                        if (!out.ok) {
                          const errObj = { $errVariant: out.$errVariant, fields: out.fields || {} };
                          const fieldList = (n.errDefs && n.errDefs[out.$errVariant]) || [];
                          let matched = false;
                          let armVal = null;
                          for (const arm of n.arms) {
                            const m = matchPattern(arm.pat, errObj, fieldList);
                            if (m) {
                              matched = true;
                              if (n.earlyExit) rollbackActiveTxs();
                              armVal = evalExpr(arm.body, { ...env, ...m }, allowedCaps, reqPorts);
                              break;
                            }
                          }
                          if (!matched) {
                            rollbackActiveTxs();
                            return reqPorts.Http.fail({ args: [500, "INTERNAL_ERROR", "INTERNAL", "Unhandled port error", []], ingress, toPlainJson });
                          }
                          if (n.earlyExit) return armVal;
                          env[n.id] = armVal;
                        } else {
                          env[n.id] = out.value;
                          if (n.linearTx && out.value) activeTxs.push(out.value);
                          if (n.port === "Db" && n.op === "txCommit") activeTxs.length = 0;
                        }
                      } else {
                        env[n.id] = out;
                      }
                    }

                    const emitted = evalExpr(artSpec.emit, env, allowedCaps, reqPorts);
                    return emitted;
                  } catch (err) {
                    rollbackActiveTxs();
                    if (reqPorts?.Http?.fail) {
                      return reqPorts.Http.fail({ args: [500, "INTERNAL_ERROR", "INTERNAL", "Internal execution error", []], ingress, toPlainJson });
                    }
                    throw err;
                  }
                }

                export function createRosettaHost(ports) {
                  const trace = [];
                  let wasmMemory = null;
                  const imports = {
                    rosetta: {
                      port_call(artIdx, mode, _p2, _p3, inPtr, inLen) {
                        const entry = ARTIFACT_TABLE[artIdx];
                        if (!entry) return 0n;
                        if (typeof ports?.onInvoke === "function") {
                          ports.onInvoke(entry.artifact, inPtr, inLen);
                        }
                        if (!ports || !ports.Http || !wasmMemory || mode === 0) {
                          return BigInt(inLen);
                        }
                        const inSlice = new Uint8Array(wasmMemory.buffer, inPtr, inLen);
                        const ingress = JSON.parse(UTF8_DEC.decode(inSlice));
                        const artSpec = EXECUTABLE_ARTIFACTS[artIdx];
                        const httpOut = executeArtifactDag(artSpec, ports, ingress, (a, n, l) => trace.push({ artIdx: a, nodeIdx: n, len: l }));
                        const serialized = UTF8_ENC.encode(JSON.stringify(httpOut));
                        const outPtr = Math.max(131072, ((inPtr + inLen + 7) & ~7));
                        const needed = outPtr + serialized.byteLength;
                        if (needed > wasmMemory.buffer.byteLength) {
                          const extraPages = Math.ceil((needed - wasmMemory.buffer.byteLength) / 65536);
                          wasmMemory.grow(extraPages);
                        }
                        new Uint8Array(wasmMemory.buffer, outPtr, serialized.byteLength).set(serialized);
                        return (BigInt(outPtr) << 32n) | BigInt(serialized.byteLength);
                      },
                      trace_node(artIdx, nodeIdx, len) {
                        trace.push({ artIdx, nodeIdx, len });
                      }
                    }
                  };
                  return { imports, trace, bindMemory: (mem) => { wasmMemory = mem; } };
                }

                export async function instantiateRosetta(wasmBytes, ports = {}) {
                  const host = createRosettaHost(ports);
                  const { instance } = await WebAssembly.instantiate(wasmBytes, host.imports);
                  const memory = instance.exports.memory;
                  host.bindMemory(memory);

                  function invokeHttp(indexOrName, ingress) {
                    const idx = typeof indexOrName === "number"
                      ? indexOrName
                      : ARTIFACT_TABLE.findIndex((a) => a.artifact === indexOrName);
                    if (idx < 0) throw new Error("Unknown artifact: " + indexOrName);
                    const reqBytes = UTF8_ENC.encode(JSON.stringify(ingress));
                    const inPtr = 0;
                    if (reqBytes.byteLength + 131072 > memory.buffer.byteLength) {
                      memory.grow(Math.ceil((reqBytes.byteLength + 131072 - memory.buffer.byteLength) / 65536));
                    }
                    new Uint8Array(memory.buffer, inPtr, reqBytes.byteLength).set(reqBytes);
                    const packed = instance.exports.rosetta_invoke(idx, inPtr, reqBytes.byteLength);
                    const outPtr = Number(packed >> 32n);
                    const outLen = Number(packed & 0xFFFFFFFFn);
                    const outJson = UTF8_DEC.decode(new Uint8Array(memory.buffer, outPtr, outLen));
                    return JSON.parse(outJson);
                  }

                  return {
                    moduleName: MODULE_NAME,
                    capabilities: DECLARED_CAPABILITIES,
                    artifactTable: ARTIFACT_TABLE,
                    schemaRegistry: SCHEMA_REGISTRY,
                    dagIndex: DAG_INDEX,
                    artifactCount: () => instance.exports.rosetta_artifact_count(),
                    invokeByIndex: (idx, len = 0) => instance.exports.rosetta_invoke(idx, 0, len),
                    invokeHttp,
                    exports: instance.exports,
                    trace: host.trace
                  };
                }
                """.formatted(
                jsQuote(lir.moduleName()),
                capsArray,
                routesJson.toString(),
                lir.dagIndex().toJson(),
                schemasJson,
                execArtsJson
        );
    }

    private static void writeSection(ByteArrayOutputStream out, int sectionId, byte[] payload) {
        out.write(sectionId);
        writeU32(out, payload.length);
        out.writeBytes(payload);
    }

    private static void writeBytesWithLen(ByteArrayOutputStream out, byte[] bytes) {
        writeU32(out, bytes.length);
        out.writeBytes(bytes);
    }

    private static void writeName(ByteArrayOutputStream out, String s) {
        byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
        writeU32(out, utf8.length);
        out.writeBytes(utf8);
    }

    private static void writeU32(ByteArrayOutputStream out, int value) {
        int v = value;
        do {
            int b = v & 0x7F;
            v >>>= 7;
            if (v != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (v != 0);
    }

    private static void writeS32(ByteArrayOutputStream out, int value) {
        int v = value;
        boolean more = true;
        while (more) {
            int b = v & 0x7F;
            v >>= 7;
            if ((v == 0 && (b & 0x40) == 0) || (v == -1 && (b & 0x40) != 0)) {
                more = false;
            } else {
                b |= 0x80;
            }
            out.write(b);
        }
    }

    public static String toKebab(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 4);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '_' || c == '.' || c == ' ') {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '-') sb.append('-');
            } else if (c >= 'A' && c <= 'Z') {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '-') sb.append('-');
                sb.append((char) (c + ('a' - 'A')));
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString().replaceAll("^-+|-+$", "");
    }

    private static String sanitizeExport(String name) {
        return name.replaceAll("[^A-Za-z0-9_]", "_");
    }

    private static String jsQuote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
