package dev.rosetta.compiler.backend.wasm;

import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import dev.rosetta.compiler.lir.LirModule;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Post-emit capability confinement and structural verifier for Target #2 ({@code wasm:wit} / {@code js:esm}),
 * enforcing the same security and determinism guarantees as {@code CapabilityBytecodeVerifier} on JVM Target #1.
 */
public final class WasmCapabilityVerifier {

    private static final Pattern WIT_IMPORT_PATTERN = Pattern.compile("^\\s*import\\s+([a-z0-9:/-]+)\\s*;", Pattern.MULTILINE);
    private static final List<String> FORBIDDEN_JS_TOKENS = List.of(
            "node:fs", "node:child_process", "node:process", "child_process",
            "eval(", "new Function(", "globalThis.fetch", "process.env"
    );

    private WasmCapabilityVerifier() {
    }

    public static List<String> inspect(CompiledWasmUnit unit, LirModule lir) {
        List<String> violations = new ArrayList<>();
        byte[] bytes = unit.wasmBytes();
        if (bytes.length < 8
                || bytes[0] != 0x00 || bytes[1] != 0x61 || bytes[2] != 0x73 || bytes[3] != 0x6d
                || bytes[4] != 0x01 || bytes[5] != 0x00 || bytes[6] != 0x00 || bytes[7] != 0x00) {
            violations.add("Invalid WebAssembly 1.0 magic/version header");
        }

        Set<String> declaredCaps = WasmWitBackend.collectDeclaredCapabilities(lir);
        Set<String> allowedWitImports = new java.util.LinkedHashSet<>();
        for (String cap : declaredCaps) {
            allowedWitImports.add("port-" + WasmWitBackend.toKebab(cap));
        }

        Matcher m = WIT_IMPORT_PATTERN.matcher(unit.witSource());
        while (m.find()) {
            String imp = m.group(1);
            if (!allowedWitImports.contains(imp)) {
                violations.add("Undeclared WIT capability import: " + imp);
            }
        }

        String js = unit.jsAdapterSource();
        for (String forbidden : FORBIDDEN_JS_TOKENS) {
            if (js.contains(forbidden)) {
                violations.add("Forbidden ambient JS/ESM capability token: " + forbidden);
            }
        }

        String embeddedDag = extractCustomSectionUtf8(bytes, "rosetta.dag-index");
        String expectedDag = lir.dagIndex().toJson();
        if (embeddedDag == null) {
            violations.add("Missing custom section 'rosetta.dag-index' in .wasm binary");
        } else if (!expectedDag.equals(embeddedDag)) {
            violations.add("Embedded WASM dag-index differs from target-agnostic LIR DagIndex");
        }

        return List.copyOf(violations);
    }

    public static void verify(CompiledWasmUnit unit, LirModule lir) {
        List<String> violations = inspect(unit, lir);
        if (!violations.isEmpty()) {
            throw new IllegalStateException("WASM/WIT capability verification failed: " + String.join("; ", violations));
        }
    }

    public static String extractCustomSectionUtf8(byte[] wasm, String sectionName) {
        int pos = 8;
        while (pos < wasm.length) {
            int secId = wasm[pos++] & 0xFF;
            int[] lenRes = readU32(wasm, pos);
            int secLen = lenRes[0];
            pos = lenRes[1];
            int secEnd = pos + secLen;
            if (secEnd > wasm.length) {
                return null;
            }
            if (secId == 0) {
                int[] nameLenRes = readU32(wasm, pos);
                int nameLen = nameLenRes[0];
                int nameStart = nameLenRes[1];
                if (nameStart + nameLen <= secEnd) {
                    String name = new String(wasm, nameStart, nameLen, StandardCharsets.UTF_8);
                    if (sectionName.equals(name)) {
                        int dataStart = nameStart + nameLen;
                        return new String(wasm, dataStart, secEnd - dataStart, StandardCharsets.UTF_8);
                    }
                }
            }
            pos = secEnd;
        }
        return null;
    }

    private static int[] readU32(byte[] buf, int offset) {
        int result = 0;
        int shift = 0;
        int pos = offset;
        while (pos < buf.length) {
            int b = buf[pos++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        return new int[]{result, pos};
    }
}
