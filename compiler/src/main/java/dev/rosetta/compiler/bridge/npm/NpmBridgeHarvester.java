package dev.rosetta.compiler.bridge.npm;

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
 * Polyglot Dependency Bridge #2 ({@code DEC-06}): harvests TypeScript {@code .d.ts} declarations
 * from npm packages and projects minimal-token Rosetta {@code port} capability stubs with mandatory
 * boundary sanitization ({@code null|undefined|?} -> {@code opt[T]}, JS errors / rejected Promises -> {@code ExtErr}).
 */
public final class NpmBridgeHarvester implements ForeignRegistry {

    private static final Pattern FN_DECL = Pattern.compile(
            "(?:export\\s+)?(?:declare\\s+)?function\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:<[^>]*>)?\\s*\\(([^)]*)\\)\\s*:\\s*([^;\\r\\n{]+)");
    private static final Pattern METHOD_DECL = Pattern.compile(
            "^\\s*(?:readonly\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*(?:<[^>]*>)?\\s*\\(([^)]*)\\)\\s*:\\s*([^;\\r\\n{]+)",
            Pattern.MULTILINE);
    private static final Set<String> RESERVED_KEYWORDS = Set.of(
            "function", "if", "for", "while", "switch", "return", "constructor", "import", "export", "type", "interface"
    );

    private static final List<VariantDeclAst> DEFAULT_EXT_ERR = List.of(
            new VariantDeclAst("ExtErr", List.of(
                    new FieldDeclAst(List.of(), "kind", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC),
                    new FieldDeclAst(List.of(), "msg", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC)
            ))
    );

    @Override
    public String ecosystem() {
        return "npm";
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

    public PortDeclAst harvestFromDts(
            String portName,
            String coordinate,
            String dtsSource,
            Set<String> requestedOperations
    ) {
        Objects.requireNonNull(portName, "portName");
        Map<String, PortOpAst> ops = new LinkedHashMap<>();
        parseDts(dtsSource == null ? "" : dtsSource, requestedOperations, ops);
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
            throw new IllegalArgumentException("npm declaration path does not exist: " + path);
        }
        try {
            if (Files.isDirectory(path)) {
                try (Stream<Path> walk = Files.walk(path)) {
                    for (Path file : walk.filter(p -> p.toString().endsWith(".d.ts")).sorted().toList()) {
                        parseDts(Files.readString(file, StandardCharsets.UTF_8), requestedOps, out);
                    }
                }
            } else {
                parseDts(Files.readString(path, StandardCharsets.UTF_8), requestedOps, out);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed harvesting .d.ts from " + path, ex);
        }
    }

    private static void parseDts(String raw, Set<String> requestedOps, Map<String, PortOpAst> out) {
        String cleaned = stripComments(raw);
        matchPattern(FN_DECL, cleaned, requestedOps, out);
        matchPattern(METHOD_DECL, cleaned, requestedOps, out);
    }

    private static void matchPattern(
            Pattern pattern,
            String source,
            Set<String> requestedOps,
            Map<String, PortOpAst> out
    ) {
        Matcher m = pattern.matcher(source);
        while (m.find()) {
            String name = m.group(1);
            if (RESERVED_KEYWORDS.contains(name) || out.containsKey(name)) {
                continue;
            }
            if (requestedOps != null && !requestedOps.isEmpty() && !requestedOps.contains(name)) {
                continue;
            }
            List<ParamDeclAst> params = parseParams(m.group(2));
            TypeSpecAst ret = mapTsType(m.group(3).trim());
            out.put(name, new PortOpAst(name, List.of(), params, ret, DEFAULT_EXT_ERR, SourceSpan.SYNTHETIC));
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
            if (p.startsWith("...")) {
                p = p.substring(3).trim();
            }
            int colon = p.indexOf(':');
            String namePart = colon >= 0 ? p.substring(0, colon).trim() : ("arg" + idx);
            String typePart = colon >= 0 ? p.substring(colon + 1).trim() : "string";
            boolean optional = namePart.endsWith("?");
            if (optional) {
                namePart = namePart.substring(0, namePart.length() - 1).trim();
            }
            TypeSpecAst mapped = mapTsType(typePart);
            if (optional && !(mapped instanceof TypeSpecAst.ContainerType c && "opt".equals(c.kind()))) {
                mapped = new TypeSpecAst.ContainerType("opt", List.of(mapped));
            }
            out.add(new ParamDeclAst(List.of(), sanitizeName(namePart, idx), mapped));
            idx++;
        }
        return out;
    }

    public static TypeSpecAst mapTsType(String rawType) {
        String t = rawType == null ? "unit" : rawType.trim();
        while (t.startsWith("(") && t.endsWith(")")) {
            t = t.substring(1, t.length() - 1).trim();
        }
        if (t.startsWith("Promise<") && t.endsWith(">")) {
            return mapTsType(t.substring("Promise<".length(), t.length() - 1));
        }
        List<String> unionParts = splitTopLevel(t, '|');
        if (unionParts.size() > 1) {
            boolean nullable = false;
            List<String> nonNull = new ArrayList<>();
            for (String up : unionParts) {
                String u = up.trim();
                if ("null".equals(u) || "undefined".equals(u)) {
                    nullable = true;
                } else {
                    nonNull.add(u);
                }
            }
            if (nullable && nonNull.size() == 1) {
                TypeSpecAst inner = mapTsType(nonNull.get(0));
                return (inner instanceof TypeSpecAst.ContainerType c && "opt".equals(c.kind()))
                        ? inner
                        : new TypeSpecAst.ContainerType("opt", List.of(inner));
            }
            boolean allStringLits = !nonNull.isEmpty() && nonNull.stream()
                    .allMatch(s -> (s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")));
            if (allStringLits) {
                List<String> variants = nonNull.stream()
                        .map(s -> s.substring(1, s.length() - 1).replaceAll("[^A-Za-z0-9_]", "_"))
                        .toList();
                TypeSpecAst en = new TypeSpecAst.EnumType(variants);
                return nullable ? new TypeSpecAst.ContainerType("opt", List.of(en)) : en;
            }
            if (!nonNull.isEmpty()) {
                TypeSpecAst first = mapTsType(nonNull.get(0));
                return nullable ? new TypeSpecAst.ContainerType("opt", List.of(first)) : first;
            }
        }
        if (t.endsWith("[]")) {
            return new TypeSpecAst.ContainerType("list", List.of(mapTsType(t.substring(0, t.length() - 2))));
        }
        if ((t.startsWith("Array<") || t.startsWith("ReadonlyArray<")) && t.endsWith(">")) {
            String inner = t.substring(t.indexOf('<') + 1, t.length() - 1);
            return new TypeSpecAst.ContainerType("list", List.of(mapTsType(inner)));
        }
        if ((t.startsWith("Record<") || t.startsWith("Map<")) && t.endsWith(">")) {
            String inner = t.substring(t.indexOf('<') + 1, t.length() - 1);
            List<String> kv = splitTopLevel(inner, ',');
            if (kv.size() == 2) {
                return new TypeSpecAst.ContainerType("map", List.of(mapTsType(kv.get(0)), mapTsType(kv.get(1))));
            }
        }
        return switch (t) {
            case "string" -> new TypeSpecAst.PrimType("str", List.of());
            case "number" -> new TypeSpecAst.PrimType("dec", List.of());
            case "bigint" -> new TypeSpecAst.PrimType("int", List.of());
            case "boolean" -> new TypeSpecAst.PrimType("bool", List.of());
            case "void", "undefined", "never" -> new TypeSpecAst.PrimType("unit", List.of());
            case "Uint8Array", "Buffer", "ArrayBuffer" -> new TypeSpecAst.PrimType("bytes", List.of());
            case "Date" -> new TypeSpecAst.PrimType("time", List.of());
            case "unknown", "any", "object" -> new TypeSpecAst.PrimType("str", List.of());
            default -> {
                String clean = t.replaceAll("<.*>", "").replaceAll("[^A-Za-z0-9_]", "");
                yield clean.isEmpty()
                        ? new TypeSpecAst.PrimType("str", List.of())
                        : new TypeSpecAst.RefType(clean, List.of());
            }
        };
    }

    private static String stripComments(String src) {
        String noBlock = src.replaceAll("/\\*.*?\\*/", " ");
        return noBlock.replaceAll("//[^\\r\\n]*", "");
    }

    private static List<String> splitTopLevel(String input, char sep) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '<' || c == '(' || c == '[' || c == '{') depth++;
            else if (c == '>' || c == ')' || c == ']' || c == '}') depth = Math.max(0, depth - 1);
            else if (c == sep && depth == 0) {
                parts.add(input.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(input.substring(start));
        return parts;
    }

    private static String sanitizeName(String raw, int idx) {
        String s = raw.replaceAll("[^A-Za-z0-9_]", "");
        return (s.isEmpty() || Character.isDigit(s.charAt(0))) ? ("arg" + idx) : s;
    }

    private static String normalizeCoord(String coordinate) {
        if (coordinate == null || coordinate.isBlank()) {
            return "npm:unknown@0.0.0";
        }
        return coordinate.startsWith("npm:") ? coordinate : "npm:" + coordinate;
    }
}
