package dev.rosetta.compiler.bridge.pypi;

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
 * Polyglot Dependency Bridge #3 ({@code DEC-06}): harvests PEP 484/561 Python {@code .pyi} stub files
 * from PyPI packages and projects minimal-token Rosetta {@code port} capability stubs with mandatory
 * boundary sanitization ({@code Optional[T] / T | None} -> {@code opt[T]}, Python {@code Exception} -> {@code ExtErr}).
 */
public final class PypiBridgeHarvester implements ForeignRegistry {

    private static final Pattern DEF_DECL = Pattern.compile(
            "^\\s*(?:async\\s+)?def\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)\\s*(?:->\\s*([^:\\r\\n]+))?\\s*:",
            Pattern.MULTILINE);

    private static final List<VariantDeclAst> DEFAULT_EXT_ERR = List.of(
            new VariantDeclAst("ExtErr", List.of(
                    new FieldDeclAst(List.of(), "kind", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC),
                    new FieldDeclAst(List.of(), "msg", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC)
            ))
    );

    @Override
    public String ecosystem() {
        return "pypi";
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

    public PortDeclAst harvestFromPyi(
            String portName,
            String coordinate,
            String pyiSource,
            Set<String> requestedOperations
    ) {
        Objects.requireNonNull(portName, "portName");
        Map<String, PortOpAst> ops = new LinkedHashMap<>();
        parsePyi(pyiSource == null ? "" : pyiSource, requestedOperations, ops);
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
            throw new IllegalArgumentException("PyPI stub path does not exist: " + path);
        }
        try {
            if (Files.isDirectory(path)) {
                try (Stream<Path> walk = Files.walk(path)) {
                    for (Path file : walk.filter(p -> p.toString().endsWith(".pyi")).sorted().toList()) {
                        parsePyi(Files.readString(file, StandardCharsets.UTF_8), requestedOps, out);
                    }
                }
            } else {
                parsePyi(Files.readString(path, StandardCharsets.UTF_8), requestedOps, out);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed harvesting .pyi from " + path, ex);
        }
    }

    private static void parsePyi(String raw, Set<String> requestedOps, Map<String, PortOpAst> out) {
        String cleaned = raw.replaceAll("#[^\\r\\n]*", "");
        Matcher m = DEF_DECL.matcher(cleaned);
        while (m.find()) {
            String name = m.group(1);
            if (name.startsWith("_") || out.containsKey(name)) {
                continue;
            }
            if (requestedOps != null && !requestedOps.isEmpty() && !requestedOps.contains(name)) {
                continue;
            }
            List<ParamDeclAst> params = parseParams(m.group(2));
            String retRaw = m.group(3);
            TypeSpecAst ret = (retRaw == null || retRaw.isBlank())
                    ? new TypeSpecAst.PrimType("unit", List.of())
                    : mapPythonType(retRaw.trim());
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
            if (p.isEmpty() || "self".equals(p) || "cls".equals(p) || "/".equals(p) || "*".equals(p)) {
                continue;
            }
            while (p.startsWith("*")) {
                p = p.substring(1).trim();
            }
            boolean hasNoneDefault = false;
            int eq = findTopLevelChar(p, '=');
            if (eq >= 0) {
                String defVal = p.substring(eq + 1).trim();
                hasNoneDefault = "None".equals(defVal);
                p = p.substring(0, eq).trim();
            }
            int colon = findTopLevelChar(p, ':');
            String namePart = colon >= 0 ? p.substring(0, colon).trim() : p;
            if ("self".equals(namePart) || "cls".equals(namePart)) {
                continue;
            }
            String typePart = colon >= 0 ? p.substring(colon + 1).trim() : "str";
            TypeSpecAst mapped = mapPythonType(typePart);
            if (hasNoneDefault && !(mapped instanceof TypeSpecAst.ContainerType c && "opt".equals(c.kind()))) {
                mapped = new TypeSpecAst.ContainerType("opt", List.of(mapped));
            }
            out.add(new ParamDeclAst(List.of(), sanitizeName(namePart, idx), mapped));
            idx++;
        }
        return out;
    }

    public static TypeSpecAst mapPythonType(String rawType) {
        String t = rawType == null ? "unit" : rawType.trim();
        if (t.startsWith("Awaitable[") && t.endsWith("]")) {
            return mapPythonType(t.substring("Awaitable[".length(), t.length() - 1));
        }
        if (t.startsWith("Optional[") && t.endsWith("]")) {
            TypeSpecAst inner = mapPythonType(t.substring("Optional[".length(), t.length() - 1));
            return (inner instanceof TypeSpecAst.ContainerType c && "opt".equals(c.kind()))
                    ? inner
                    : new TypeSpecAst.ContainerType("opt", List.of(inner));
        }
        List<String> unionParts = splitTopLevel(t, '|');
        if (unionParts.size() > 1) {
            boolean nullable = false;
            List<String> nonNone = new ArrayList<>();
            for (String up : unionParts) {
                String u = up.trim();
                if ("None".equals(u)) {
                    nullable = true;
                } else {
                    nonNone.add(u);
                }
            }
            if (!nonNone.isEmpty()) {
                TypeSpecAst first = mapPythonType(nonNone.get(0));
                if (nullable && !(first instanceof TypeSpecAst.ContainerType c && "opt".equals(c.kind()))) {
                    return new TypeSpecAst.ContainerType("opt", List.of(first));
                }
                return first;
            }
        }
        if ((t.startsWith("list[") || t.startsWith("List[") || t.startsWith("Sequence[") || t.startsWith("set["))
                && t.endsWith("]")) {
            String inner = t.substring(t.indexOf('[') + 1, t.length() - 1);
            return new TypeSpecAst.ContainerType("list", List.of(mapPythonType(inner)));
        }
        if ((t.startsWith("dict[") || t.startsWith("Dict[") || t.startsWith("Mapping[")) && t.endsWith("]")) {
            String inner = t.substring(t.indexOf('[') + 1, t.length() - 1);
            List<String> kv = splitTopLevel(inner, ',');
            if (kv.size() == 2) {
                return new TypeSpecAst.ContainerType("map", List.of(mapPythonType(kv.get(0)), mapPythonType(kv.get(1))));
            }
        }
        if (t.startsWith("Literal[") && t.endsWith("]")) {
            String inner = t.substring("Literal[".length(), t.length() - 1);
            List<String> items = splitTopLevel(inner, ',').stream()
                    .map(String::trim)
                    .map(s -> s.replaceAll("^['\"]|['\"]$", "").replaceAll("[^A-Za-z0-9_]", "_"))
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (!items.isEmpty()) {
                return new TypeSpecAst.EnumType(items);
            }
        }
        return switch (t) {
            case "str" -> new TypeSpecAst.PrimType("str", List.of());
            case "int" -> new TypeSpecAst.PrimType("int", List.of());
            case "float", "Decimal" -> new TypeSpecAst.PrimType("dec", List.of());
            case "bool" -> new TypeSpecAst.PrimType("bool", List.of());
            case "bytes", "bytearray" -> new TypeSpecAst.PrimType("bytes", List.of());
            case "None" -> new TypeSpecAst.PrimType("unit", List.of());
            case "datetime" -> new TypeSpecAst.PrimType("time", List.of());
            case "UUID" -> new TypeSpecAst.PrimType("uuid", List.of());
            case "Any", "object" -> new TypeSpecAst.PrimType("str", List.of());
            default -> {
                String clean = t.replaceAll("\\[.*]", "").replaceAll("[^A-Za-z0-9_]", "");
                yield clean.isEmpty()
                        ? new TypeSpecAst.PrimType("str", List.of())
                        : new TypeSpecAst.RefType(clean, List.of());
            }
        };
    }

    private static int findTopLevelChar(String s, char target) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '[' || c == '(' || c == '{') depth++;
            else if (c == ']' || c == ')' || c == '}') depth = Math.max(0, depth - 1);
            else if (c == target && depth == 0) return i;
        }
        return -1;
    }

    private static List<String> splitTopLevel(String input, char sep) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '[' || c == '(' || c == '{') depth++;
            else if (c == ']' || c == ')' || c == '}') depth = Math.max(0, depth - 1);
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
            return "pypi:unknown==0.0.0";
        }
        return coordinate.startsWith("pypi:") ? coordinate : "pypi:" + coordinate;
    }
}
