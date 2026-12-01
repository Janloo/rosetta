package dev.rosetta.compiler.backend.jvm;

import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.runtime.diag.DagIndex;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/**
 * Deterministic standalone executable Uber-JAR packager merging ASM-emitted classes,
 * {@code META-INF/rosetta/dag-index.json}, and {@code :runtime-jvm} dependencies while
 * stripping signature files and concatenating {@code META-INF/services/*} providers.
 */
public final class UberJarPackager {

    public static final String RUNTIME_MANIFEST_RESOURCE = "/META-INF/rosetta/target-runtime-jars.txt";
    private static final long DETERMINISTIC_ENTRY_EPOCH_MS = 1_735_689_600_000L;

    private UberJarPackager() {
    }

    public static Path packageJar(CompiledJvmUnit unit, Path outputJar) {
        return packageJar(unit, outputJar, resolveDefaultRuntimePaths());
    }

    public static Path packageJar(CompiledJvmUnit unit, Path outputJar, List<Path> runtimeClasspaths) {
        Objects.requireNonNull(unit, "unit");
        Objects.requireNonNull(outputJar, "outputJar");

        try {
            if (outputJar.getParent() != null) {
                Files.createDirectories(outputJar.getParent());
            }

            Manifest manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, unit.mainClassBinaryName());

            Set<String> writtenEntries = new HashSet<>();
            writtenEntries.add(JarFile.MANIFEST_NAME);
            Map<String, Set<String>> serviceLines = new LinkedHashMap<>();

            try (JarOutputStream jos = new JarOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(outputJar)), manifest)) {

                // 1. Write DagIndex metadata
                writeEntry(jos, writtenEntries, DagIndex.DEFAULT_RESOURCE_PATH,
                        unit.dagIndex().toJson().getBytes(StandardCharsets.UTF_8));

                // 2. Write emitted Rosetta module classes
                for (Map.Entry<String, byte[]> cf : unit.classFiles().entrySet()) {
                    writeEntry(jos, writtenEntries, cf.getKey(), cf.getValue());
                }

                // 3. Merge runtime JARs and class directories
                for (Path cp : runtimeClasspaths) {
                    if (Files.isDirectory(cp)) {
                        mergeDirectory(cp, jos, writtenEntries, serviceLines);
                    } else if (Files.isRegularFile(cp) && cp.toString().endsWith(".jar")) {
                        mergeJar(cp, jos, writtenEntries, serviceLines);
                    }
                }

                // 4. Write concatenated META-INF/services/* entries
                for (Map.Entry<String, Set<String>> svc : serviceLines.entrySet()) {
                    String joined = String.join("\n", svc.getValue()) + "\n";
                    writeEntry(jos, writtenEntries, svc.getKey(), joined.getBytes(StandardCharsets.UTF_8));
                }
            }
            return outputJar;
        } catch (IOException ex) {
            throw new IllegalStateException("Failed packaging Uber-JAR at " + outputJar, ex);
        }
    }

    public static List<Path> resolveDefaultRuntimePaths() {
        try (InputStream in = UberJarPackager.class.getResourceAsStream(RUNTIME_MANIFEST_RESOURCE)) {
            if (in == null) {
                return List.of();
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            List<Path> paths = new ArrayList<>();
            for (String line : content.split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    Path p = Path.of(trimmed);
                    if (Files.exists(p)) {
                        paths.add(p);
                    }
                }
            }
            return List.copyOf(paths);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed reading " + RUNTIME_MANIFEST_RESOURCE, ex);
        }
    }

    private static void mergeJar(
            Path jarPath,
            JarOutputStream jos,
            Set<String> writtenEntries,
            Map<String, Set<String>> serviceLines
    ) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = normalizeEntryName(entry.getName());
                if (shouldSkipEntry(name)) {
                    continue;
                }
                try (InputStream in = jar.getInputStream(entry)) {
                    byte[] bytes = in.readAllBytes();
                    if (isServiceFile(name)) {
                        collectServiceLines(name, bytes, serviceLines);
                    } else {
                        writeEntry(jos, writtenEntries, name, bytes);
                    }
                }
            }
        }
    }

    private static void mergeDirectory(
            Path rootDir,
            JarOutputStream jos,
            Set<String> writtenEntries,
            Map<String, Set<String>> serviceLines
    ) throws IOException {
        try (Stream<Path> walk = Files.walk(rootDir)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                String rel = normalizeEntryName(rootDir.relativize(file).toString());
                if (shouldSkipEntry(rel)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(file);
                if (isServiceFile(rel)) {
                    collectServiceLines(rel, bytes, serviceLines);
                } else {
                    writeEntry(jos, writtenEntries, rel, bytes);
                }
            }
        }
    }

    private static void collectServiceLines(
            String entryName,
            byte[] bytes,
            Map<String, Set<String>> serviceLines
    ) {
        Set<String> set = serviceLines.computeIfAbsent(entryName, k -> new LinkedHashSet<>());
        String text = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
        for (String line : text.split("\n")) {
            int hash = line.indexOf('#');
            String clean = (hash >= 0 ? line.substring(0, hash) : line).trim();
            if (!clean.isEmpty()) {
                set.add(clean);
            }
        }
    }

    private static boolean isServiceFile(String name) {
        return name.startsWith("META-INF/services/") && name.length() > "META-INF/services/".length();
    }

    private static boolean shouldSkipEntry(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (upper.equals("META-INF/MANIFEST.MF")) {
            return true;
        }
        if (upper.startsWith("META-INF/")
                && (upper.endsWith(".SF") || upper.endsWith(".DSA") || upper.endsWith(".RSA") || upper.startsWith("META-INF/SIG-"))) {
            return true;
        }
        return name.equals("module-info.class") || name.endsWith("/module-info.class");
    }

    private static String normalizeEntryName(String raw) {
        String s = raw.replace('\\', '/');
        return s.startsWith("/") ? s.substring(1) : s;
    }

    private static void writeEntry(
            JarOutputStream jos,
            Set<String> writtenEntries,
            String entryName,
            byte[] data
    ) throws IOException {
        if (!writtenEntries.add(entryName)) {
            return;
        }
        JarEntry je = new JarEntry(entryName);
        je.setTime(DETERMINISTIC_ENTRY_EPOCH_MS);
        jos.putNextEntry(je);
        jos.write(data);
        jos.closeEntry();
    }
}
