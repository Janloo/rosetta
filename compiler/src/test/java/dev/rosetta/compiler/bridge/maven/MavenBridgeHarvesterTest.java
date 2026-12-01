package dev.rosetta.compiler.bridge.maven;

import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.syntax.RosettaParser;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.port.ExtPortAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenBridgeHarvesterTest {

    @Retention(RetentionPolicy.RUNTIME)
    public @interface Nullable {
    }

    public static final class SamplePdfForeignService {
        public byte[] renderPdf(String title, BigDecimal total, UUID docId, Instant issuedAt) {
            return (title + ":" + total).getBytes();
        }

        @Nullable
        public String findWatermark(int tenantId, boolean draft, List<String> tags, Map<String, String> meta) {
            return tenantId == 0 ? null : "WM-" + tenantId;
        }

        public void unrequestedHelper() {
        }
    }

    @Test
    void harvestsClassBytesAndJarIntoMinimalParsableRosettaPortStub(@TempDir Path tempDir) throws IOException {
        String resourcePath = SamplePdfForeignService.class.getName().replace('.', '/') + ".class";
        byte[] classBytes;
        try (InputStream in = MavenBridgeHarvesterTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            classBytes = Objects.requireNonNull(in).readAllBytes();
        }

        Path sampleJar = tempDir.resolve("sample-pdf-1.0.0.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(sampleJar))) {
            jos.putNextEntry(new JarEntry(resourcePath));
            jos.write(classBytes);
            jos.closeEntry();
        }

        MavenBridgeHarvester harvester = new MavenBridgeHarvester();
        assertEquals("maven", harvester.ecosystem());

        PortDeclAst portDecl = harvester.harvestPort(
                "PdfBridge",
                "org.example:sample-pdf:1.0.0",
                List.of(sampleJar),
                Set.of("renderPdf", "findWatermark")
        );

        assertEquals(2, portDecl.ops().size(), "Unrequested operations must be excluded for token economy");
        String stubText = harvester.renderStub(portDecl);
        assertTrue(stubText.contains("port PdfBridge from \"maven:org.example:sample-pdf:1.0.0\""));
        assertTrue(stubText.contains("-> bytes ! ExtErr(kind: str, msg: str)"));
        assertTrue(stubText.contains("-> opt[str] ! ExtErr(kind: str, msg: str)"),
                "@Nullable return must be wrapped into opt[str]: " + stubText);
        assertFalse(stubText.contains("unrequestedHelper"));

        // Verify the harvested stub parses cleanly as canonical Rosetta syntax
        ModuleAst parsed = RosettaParser.parse("module harvested_test\n\n" + stubText);
        assertEquals(1, parsed.ports().size());
        assertEquals("PdfBridge", parsed.ports().get(0).name());
    }

    @Test
    void extPortAdapterSanitizesNullReturnsAndTrapsForeignExceptionsWithoutStackNoise() {
        ExtPortAdapter adapter = ExtPortAdapter.builder("maven:org.example:sample-pdf:1.0.0")
                .op("nullableLookup", args -> args.get(0).equals("missing") ? null : "FOUND")
                .op("explode", args -> {
                    throw new IllegalStateException("Foreign library boom\n\tat internal.Frame(Foo.java:99)");
                })
                .build();

        Outcome<Opt<Object>> noneOut = adapter.call("nullableLookup", List.of("missing"));
        assertTrue(noneOut.isOk());
        assertTrue(noneOut.unwrap().isNone());

        Outcome<Opt<Object>> someOut = adapter.call("nullableLookup", List.of("present"));
        assertTrue(someOut.isOk());
        assertEquals("FOUND", someOut.unwrap().unwrap());

        Outcome<Opt<Object>> trapped = adapter.call("explode", List.of());
        assertTrue(trapped.isErr());
        Outcome.Err<Opt<Object>> err = trapped.unwrapErr();
        assertEquals("ExtErr", err.variant());
        assertEquals("IllegalStateException", err.field("kind"));
        assertEquals("Foreign library boom", err.field("msg"));
        assertFalse(String.valueOf(err.field("msg")).contains("Foo.java"));
    }
}
