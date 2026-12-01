package dev.rosetta.compiler.backend.jvm;

import dev.rosetta.compiler.lir.LirModule;
import dev.rosetta.runtime.diag.DagIndex;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Target-1 JVM 21 LTS ({@code Opcodes.V21}, major version {@code 65}) classfile backend SPI.
 */
public interface ClassfileBackend {

    record CompiledJvmUnit(
            String moduleName,
            String internalPackage,
            String mainClassBinaryName,
            Map<String, String> artifactClassBinaryNames,
            Map<String, byte[]> classFiles,
            DagIndex dagIndex,
            String ddlSql
    ) {
        public CompiledJvmUnit {
            Objects.requireNonNull(moduleName, "moduleName");
            Objects.requireNonNull(internalPackage, "internalPackage");
            Objects.requireNonNull(mainClassBinaryName, "mainClassBinaryName");
            artifactClassBinaryNames = Collections.unmodifiableMap(new LinkedHashMap<>(artifactClassBinaryNames));
            classFiles = Collections.unmodifiableMap(new LinkedHashMap<>(classFiles));
            Objects.requireNonNull(dagIndex, "dagIndex");
            ddlSql = ddlSql == null ? "" : ddlSql;
        }

        public List<byte[]> artifactClassBytes() {
            return artifactClassBinaryNames.values().stream()
                    .map(cn -> classFiles.get(cn.replace('.', '/') + ".class"))
                    .filter(Objects::nonNull)
                    .toList();
        }

        public ClassLoader createInMemoryClassLoader(ClassLoader parent) {
            Map<String, byte[]> byBinaryName = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : classFiles.entrySet()) {
                if (e.getKey().endsWith(".class")) {
                    String bin = e.getKey().substring(0, e.getKey().length() - 6).replace('/', '.');
                    byBinaryName.put(bin, e.getValue());
                }
            }
            byte[] dagBytes = dagIndex.toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return new ClassLoader(parent == null ? ClassfileBackend.class.getClassLoader() : parent) {
                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    byte[] bytes = byBinaryName.get(name);
                    if (bytes == null) {
                        throw new ClassNotFoundException(name);
                    }
                    return defineClass(name, bytes, 0, bytes.length);
                }

                @Override
                public java.io.InputStream getResourceAsStream(String name) {
                    if (DagIndex.DEFAULT_RESOURCE_PATH.equals(name)
                            || ("/" + DagIndex.DEFAULT_RESOURCE_PATH).equals(name)) {
                        return new java.io.ByteArrayInputStream(dagBytes);
                    }
                    return super.getResourceAsStream(name);
                }
            };
        }
    }

    CompiledJvmUnit emit(LirModule lir);
}
