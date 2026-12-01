package dev.rosetta.compiler.bridge.wit;

import dev.rosetta.compiler.ast.DeclAst.FieldDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortOpAst;
import dev.rosetta.compiler.ast.DeclAst.VariantDeclAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.ast.SourceSpan;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.bridge.maven.ForeignRegistry;
import dev.rosetta.compiler.syntax.CanonicalFormatter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Polyglot Dependency Bridge #4 ({@code DEC-06}): harvests WebAssembly Component Model ({@code .wit})
 * interfaces and projects minimal-token Rosetta {@code port} capability stubs with kebab-case to camelCase
 * normalization and mandatory boundary sanitization ({@code option<T>} -> {@code opt[T]},
 * {@code result<T, E>} / WASM traps -> {@code ExtErr}).
 */
public final class WitBridgeHarvester implements ForeignRegistry {

    private static final Pattern WIT_FUNC = Pattern.compile(
            "([a-z][a-z0-9-]*)\\s*:\\s*func\\s*\\(([^)]*)\\)\\s*(?:->\\s*([^;\\r\\n]+))?\\s*;");

    private static final List<VariantDeclAst> DEFAULT_EXT_ERR = List.of(
            new VariantDeclAst("ExtErr", List.of(
                    new FieldDeclAst(List.of(), "kind", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC),
                    new FieldDeclAst(List.of(), "msg", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC)
            ))
    );

    @Override
    public String ecosystem() {
        return "wasm:wit";
    }

    @Override
    public PortDeclAst harvestPort(
            String portName,
            String coordinate,
            List<Path> binaryArtifacts,
            Set<String> requestedOperations
    ) {
        Objects.requireNonNull(portName, "portName");
        Map<String, PortOpAst> ops = new LinkedHashMap<>();
        for (Path path : binaryArtifacts) {
            harvestFromPath(path, requestedOperations, ops);
        }
        return new PortDeclAst(List.of(), portName, normalizeCoord(coordinate), List.copyOf(ops.values()), SourceSpan.SYNTHETIC);
    }

    public PortDeclAst harvestFromWit(
            String portName,
            String coordinate,
            String witSource,
            Set<String> requestedOperations
    ) {
        Objects.requireNonNull(portName, "portName");
        Map<String, PortOpAst> ops = new LinkedHashMap<>();
        parseWit(witSource == null ? "" : witSource, requestedOperations, ops);
        return new PortDeclAst(List.of(), portName, normalizeCoord(coordinate), List.copyOf(ops.values()), SourceSpan.SYNTHETIC);
    }

    @Override
    public String renderStub(PortDeclAst portDecl) {
        ModuleAst wrapper = new ModuleAst("stub", List.of(), List.of(portDecl), List.of(), List.of());
        String full = CanonicalFormatter.format(wrapper);
        int idx = full.indexOf("\nport ");
        return idx >= 0 ? full.substring(idx + 1) : full;
    }

    private static void harvestFromPath(Path path, Set<String> requestedOps, Map<String, PortOpAst> out) {
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("WIT path does not exist: " + path);
        }
        try {
            if (Files.isDirectory(path)) {
                try (Stream<Path> walk = Files.walk(path)) {
                    for (Path file : walk.filter(p -> p.toString().endsWith(".wit")).sorted().toList()) {
                        parseWit(Files.readString(file, StandardCharsets.UTF_8), requestedOps, out);
                    }
                }
            } else {
                parseWit(Files.readString(path, StandardCharsets.UTF_8), requestedOps, out);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed harvesting .wit from " + path, ex);
        }
    }

    private static void parseWit(String raw, Set<String> requestedOps, Map<String, PortOpAst> out) {
        String cleaned = raw.replaceAll("/\\*.*?\\*/", " ").replaceAll("//[^\\r\\n]*", "");
        Matcher m = WIT_FUNC.matcher(cleaned);
        while (m.find()) {
            String rawName = m.group(1);
            String opName = kebabToCamel(rawName);
            if (out.containsKey(opName)) {
                continue;
            }
            if (requestedOps != null && !requestedOps.isEmpty()
                    && !requestedOps.contains(opName) && !requestedOps.contains(rawName)) {
                continue;
            }
            List<ParamDeclAst> params = parseParams(m.group(2));
            String retRaw = m.group(3);
            TypeSpecAst ret = (retRaw == null || retRaw.isBlank())
                    ? new TypeSpecAst.PrimType("unit", List.of())
                    : mapWitType(retRaw.trim());
            out.put(opName, new PortOpAst(opName, List.of(), params, ret, DEFAULT_EXT_ERR, SourceSpan.SYNTHETIC));
        }
    }

    private static List<ParamDeclAst> parseParams(String rawParams) {
        String trimmed = rawParams == null ? "" : rawParams.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        List<String> parts = splitTopLevel(trimmed, ',');
        List<ParamDeclAst> out = new ArrayList<>(parts.size());
        int idx = 0;
        for (String part : parts) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            int colon = p.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String pName = kebabToCamel(p.substring(0, colon).trim());
            String pType = p.substring(colon + 1).trim();
            out.add(new ParamDeclAst(List.of(), pName.isEmpty() ? ("arg" + idx) : pName, mapWitType(pType)));
            idx++;
        }
        return out;
    }

    public static TypeSpecAst mapWitType(String rawType) {
        String t = rawType == null ? "unit" : rawType.trim();
        if (t.startsWith("result<") && t.endsWith(">")) {
            String inner = t.substring("result<".length(), t.length() - 1).trim();
            List<String> parts = splitTopLevel(inner, ',');
            String okType = parts.get(0).trim();
            if ("_".equals(okType) || okType.isEmpty()) {
                return new TypeSpecAst.PrimType("unit", List.of());
            }
            return mapWitType(okType);
        }
        if ("result".equals(t)) {
            return new TypeSpecAst.PrimType("unit", List.of());
        }
        if (t.startsWith("option<") && t.endsWith(">")) {
            String inner = t.substring("option<".length(), t.length() - 1).trim();
            return new TypeSpecAst.ContainerType("opt", List.of(mapWitType(inner)));
        }
        if ("list<u8>".equals(t)) {
            return new TypeSpecAst.PrimType("bytes", List.of());
        }
        if (t.startsWith("list<") && t.endsWith(">")) {
            String inner = t.substring("list<".length(), t.length() - 1).trim();
            return new TypeSpecAst.ContainerType("list", List.of(mapWitType(inner)));
        }
        return switch (t) {
            case "string", "char" -> new TypeSpecAst.PrimType("str", List.of());
            case "u8", "u16", "u32", "u64", "s8", "s16", "s32", "s64" -> new TypeSpecAst.PrimType("int", List.of());
            case "f32", "f64" -> new TypeSpecAst.PrimType("dec", List.of());
            case "bool" -> new TypeSpecAst.PrimType("bool", List.of());
            default -> new TypeSpecAst.RefType(kebabToPascal(t), List.of());
        };
    }

    public static String kebabToCamel(String kebab) {
        StringBuilder sb = new StringBuilder(kebab.length());
        boolean upperNext = false;
        for (int i = 0; i < kebab.length(); i++) {
            char c = kebab.charAt(i);
            if (c == '-' || c == '_') {
                upperNext = !sb.isEmpty();
            } else if (upperNext) {
                sb.append(Character.toUpperCase(c));
                upperNext = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String kebabToPascal(String kebab) {
        String camel = kebabToCamel(kebab);
        return camel.isEmpty() ? "Value" : Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
    }

    private static List<String> splitTopLevel(String input, char sep) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '<' || c == '(') depth++;
            else if (c == '>' || c == ')') depth = Math.max(0, depth - 1);
            else if (c == sep && depth == 0) {
                parts.add(input.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(input.substring(start));
        return parts;
    }

    private static String normalizeCoord(String coordinate) {
        if (coordinate == null || coordinate.isBlank()) {
            return "wasm:wit:unknown@0.1.0";
        }
        return coordinate.startsWith("wasm:wit:") ? coordinate : "wasm:wit:" + coordinate;
    }
}
