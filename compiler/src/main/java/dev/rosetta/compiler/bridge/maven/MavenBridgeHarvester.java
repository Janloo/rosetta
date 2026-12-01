package dev.rosetta.compiler.bridge.maven;

import dev.rosetta.compiler.ast.DeclAst.FieldDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortOpAst;
import dev.rosetta.compiler.ast.DeclAst.VariantDeclAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.ast.SourceSpan;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.syntax.CanonicalFormatter;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Polyglot Dependency Bridge #1: harvests public JVM methods from {@code .jar} / {@code .class}
 * artifacts via ASM {@link ClassReader} and projects minimal-token Rosetta {@code port} capability stubs
 * with mandatory boundary sanitization ({@code null/@Nullable -> opt[T]}, {@code Throwable -> ExtErr}).
 */
public final class MavenBridgeHarvester implements ForeignRegistry {

    private static final Set<String> OBJECT_METHODS = Set.of(
            "equals", "hashCode", "toString", "getClass", "notify", "notifyAll", "wait", "clone", "finalize"
    );

    private static final List<VariantDeclAst> DEFAULT_EXT_ERR = List.of(
            new VariantDeclAst("ExtErr", List.of(
                    new FieldDeclAst(List.of(), "kind", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC),
                    new FieldDeclAst(List.of(), "msg", new TypeSpecAst.PrimType("str", List.of()), null, SourceSpan.SYNTHETIC)
            ))
    );

    @Override
    public String ecosystem() {
        return "maven";
    }

    @Override
    public PortDeclAst harvestPort(
            String portName,
            String coordinate,
            List<Path> binaryArtifacts,
            Set<String> requestedOperations
    ) {
        Objects.requireNonNull(portName, "portName");
        String normCoord = normalizeCoord(coordinate);
        Map<String, PortOpAst> harvestedOps = new LinkedHashMap<>();

        for (Path path : binaryArtifacts) {
            harvestFromPath(path, requestedOperations, harvestedOps);
        }

        return new PortDeclAst(
                List.of(),
                portName,
                normCoord,
                List.copyOf(harvestedOps.values()),
                SourceSpan.SYNTHETIC
        );
    }

    public PortDeclAst harvestFromClassBytes(
            String portName,
            String coordinate,
            byte[] classBytes,
            Set<String> requestedOperations
    ) {
        Map<String, PortOpAst> harvestedOps = new LinkedHashMap<>();
        inspectClassBytes(classBytes, requestedOperations, harvestedOps);
        return new PortDeclAst(
                List.of(),
                portName,
                normalizeCoord(coordinate),
                List.copyOf(harvestedOps.values()),
                SourceSpan.SYNTHETIC
        );
    }

    @Override
    public String renderStub(PortDeclAst portDecl) {
        ModuleAst wrapper = new ModuleAst("stub", List.of(), List.of(portDecl), List.of(), List.of());
        String full = CanonicalFormatter.format(wrapper);
        int idx = full.indexOf("\nport ");
        return idx >= 0 ? full.substring(idx + 1) : full;
    }

    private static void harvestFromPath(
            Path path,
            Set<String> requestedOps,
            Map<String, PortOpAst> out
    ) {
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("Artifact path does not exist: " + path);
        }
        try {
            if (Files.isDirectory(path)) {
                try (Stream<Path> walk = Files.walk(path)) {
                    for (Path file : walk.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                        if (!file.getFileName().toString().equals("module-info.class")) {
                            inspectClassBytes(Files.readAllBytes(file), requestedOps, out);
                        }
                    }
                }
            } else if (path.toString().endsWith(".class")) {
                inspectClassBytes(Files.readAllBytes(path), requestedOps, out);
            } else if (path.toString().endsWith(".jar")) {
                try (JarFile jar = new JarFile(path.toFile())) {
                    List<JarEntry> entries = jar.stream()
                            .filter(e -> !e.isDirectory() && e.getName().endsWith(".class")
                                    && !e.getName().endsWith("module-info.class")
                                    && !e.getName().startsWith("META-INF/"))
                            .toList();
                    for (JarEntry entry : entries) {
                        try (InputStream in = jar.getInputStream(entry)) {
                            inspectClassBytes(in.readAllBytes(), requestedOps, out);
                        }
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed harvesting bytecode from " + path, ex);
        }
    }

    private static void inspectClassBytes(
            byte[] classBytes,
            Set<String> requestedOps,
            Map<String, PortOpAst> out
    ) {
        ClassReader reader = new ClassReader(classBytes);
        if ((reader.getAccess() & Opcodes.ACC_PUBLIC) == 0) {
            return;
        }
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access,
                    String name,
                    String descriptor,
                    String signature,
                    String[] exceptions
            ) {
                boolean isPublic = (access & Opcodes.ACC_PUBLIC) != 0;
                boolean isSyntheticOrBridge = (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0;
                if (!isPublic || isSyntheticOrBridge
                        || name.startsWith("<")
                        || OBJECT_METHODS.contains(name)) {
                    return null;
                }
                if (requestedOps != null && !requestedOps.isEmpty() && !requestedOps.contains(name)) {
                    return null;
                }
                if (out.containsKey(name)) {
                    return null;
                }

                Type methodType = Type.getMethodType(descriptor);
                Type[] argTypes = methodType.getArgumentTypes();
                Type retType = methodType.getReturnType();

                boolean[] nullableReturn = new boolean[]{false};
                List<String> paramNames = new ArrayList<>(argTypes.length);

                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitParameter(String paramName, int paramAccess) {
                        if (paramName != null && !paramName.isBlank()) {
                            paramNames.add(paramName);
                        }
                    }

                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (desc != null && desc.toLowerCase().contains("nullable")) {
                            nullableReturn[0] = true;
                        }
                        return null;
                    }

                    @Override
                    public void visitEnd() {
                        List<ParamDeclAst> params = new ArrayList<>(argTypes.length);
                        for (int i = 0; i < argTypes.length; i++) {
                            String pName = i < paramNames.size() ? paramNames.get(i) : "arg" + i;
                            params.add(new ParamDeclAst(List.of(), pName, mapJvmType(argTypes[i], false)));
                        }
                        TypeSpecAst mappedRet = mapJvmType(retType, nullableReturn[0]);
                        out.put(name, new PortOpAst(
                                name,
                                List.of(),
                                params,
                                mappedRet,
                                DEFAULT_EXT_ERR,
                                SourceSpan.SYNTHETIC
                        ));
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
    }

    public static TypeSpecAst mapJvmType(Type jvmType, boolean forceOptional) {
        TypeSpecAst core = switch (jvmType.getSort()) {
            case Type.VOID -> new TypeSpecAst.PrimType("unit", List.of());
            case Type.BOOLEAN -> new TypeSpecAst.PrimType("bool", List.of());
            case Type.BYTE, Type.SHORT, Type.INT, Type.LONG -> new TypeSpecAst.PrimType("int", List.of());
            case Type.FLOAT, Type.DOUBLE -> new TypeSpecAst.PrimType("dec", List.of());
            case Type.CHAR -> new TypeSpecAst.PrimType("str", List.of());
            case Type.ARRAY -> {
                if (jvmType.getElementType().getSort() == Type.BYTE && jvmType.getDimensions() == 1) {
                    yield new TypeSpecAst.PrimType("bytes", List.of());
                }
                yield new TypeSpecAst.ContainerType("list", List.of(mapJvmType(jvmType.getElementType(), false)));
            }
            case Type.OBJECT -> switch (jvmType.getClassName()) {
                case "java.lang.String", "java.lang.CharSequence" -> new TypeSpecAst.PrimType("str", List.of());
                case "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte" ->
                        new TypeSpecAst.PrimType("int", List.of());
                case "java.math.BigDecimal", "java.lang.Double", "java.lang.Float", "java.lang.Number" ->
                        new TypeSpecAst.PrimType("dec", List.of());
                case "java.lang.Boolean" -> new TypeSpecAst.PrimType("bool", List.of());
                case "java.util.UUID" -> new TypeSpecAst.PrimType("uuid", List.of());
                case "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime" ->
                        new TypeSpecAst.PrimType("time", List.of());
                case "java.util.Optional", "dev.rosetta.runtime.core.Opt" ->
                        new TypeSpecAst.ContainerType("opt", List.of(new TypeSpecAst.PrimType("str", List.of())));
                case "java.util.List", "java.util.Collection", "java.util.Set" ->
                        new TypeSpecAst.ContainerType("list", List.of(new TypeSpecAst.PrimType("str", List.of())));
                case "java.util.Map" ->
                        new TypeSpecAst.ContainerType("map", List.of(
                                new TypeSpecAst.PrimType("str", List.of()),
                                new TypeSpecAst.PrimType("str", List.of())));
                default -> {
                    String cn = jvmType.getClassName();
                    int dot = cn.lastIndexOf('.');
                    String simple = dot >= 0 ? cn.substring(dot + 1) : cn;
                    yield new TypeSpecAst.RefType(simple.replace('$', '_'), List.of());
                }
            };
            default -> new TypeSpecAst.PrimType("str", List.of());
        };
        if (forceOptional
                && !(core instanceof TypeSpecAst.ContainerType c && "opt".equals(c.kind()))
                && !(core instanceof TypeSpecAst.PrimType p && "unit".equals(p.name()))) {
            return new TypeSpecAst.ContainerType("opt", List.of(core));
        }
        return core;
    }

    private static String normalizeCoord(String coordinate) {
        if (coordinate == null || coordinate.isBlank()) {
            return "maven:unknown:artifact:0.0.0";
        }
        return coordinate.startsWith("maven:") ? coordinate : "maven:" + coordinate;
    }
}
