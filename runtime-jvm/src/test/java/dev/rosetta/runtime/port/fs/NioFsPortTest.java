package dev.rosetta.runtime.port.fs;

import dev.rosetta.runtime.core.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class NioFsPortTest {

    @TempDir
    Path tempDir;

    @Test
    void atomicWriteAndIdempotentOverwriteLeaveZeroTmpFiles() throws IOException {
        Path exportRoot = tempDir.resolve("exports");
        NioFsPort fs = new NioFsPort(exportRoot);

        byte[] payload1 = "{\"id\":\"1\",\"v\":1}".getBytes(StandardCharsets.UTF_8);
        Outcome<FsWriteResult> first = fs.writeAtomic("record-1.json", payload1);
        assertTrue(first.isOk());
        assertEquals("record-1.json", first.unwrap().fileName());
        assertEquals(payload1.length, first.unwrap().bytesWritten());
        assertEquals("{\"id\":\"1\",\"v\":1}", Files.readString(exportRoot.resolve("record-1.json")));

        Outcome<FsWriteResult> second = fs.writeAtomicUtf8("record-1.json", "{\"id\":\"1\",\"v\":2}");
        assertTrue(second.isOk());
        assertEquals("{\"id\":\"1\",\"v\":2}", Files.readString(exportRoot.resolve("record-1.json")));
        assertZeroTmpFiles(exportRoot);
    }

    @Test
    void flt2DirectoryObstacleReturnsIoFailAndLeavesZeroTmpFiles() throws IOException {
        Path exportRoot = tempDir.resolve("exports-flt2");
        NioFsPort fs = new NioFsPort(exportRoot);

        Path obstacleDir = exportRoot.resolve("record-blocked.json");
        Files.createDirectories(obstacleDir);
        Path blockerFile = obstacleDir.resolve("blocker.txt");
        Files.writeString(blockerFile, "keep", StandardCharsets.UTF_8);

        Outcome<FsWriteResult> result = fs.writeAtomicUtf8("record-blocked.json", "{\"must\":\"fail\"}");
        assertTrue(result.isErr());
        assertEquals("IoFail", result.unwrapErr().variant());
        assertEquals("EISDIR", result.unwrapErr().field("errno"));

        assertTrue(Files.exists(blockerFile), "Existing directory obstacle contents must remain untouched");
        assertZeroTmpFiles(exportRoot);
    }

    @Test
    void rejectsPathTraversalAndUnsafeFileNames() throws IOException {
        Path exportRoot = tempDir.resolve("exports-safe");
        Files.createDirectories(exportRoot);
        NioFsPort fs = new NioFsPort(exportRoot);

        List<String> maliciousNames = List.of(
                "../evil.json",
                "..\\evil.json",
                "nested/evil.json",
                "nested\\evil.json",
                ".",
                "..",
                "",
                "   ",
                "C:evil.json",
                "bad\0name.json"
        );

        for (String bad : maliciousNames) {
            Outcome<FsWriteResult> out = fs.writeAtomicUtf8(bad, "{}");
            assertTrue(out.isErr(), () -> "Expected rejection for: " + bad);
            assertEquals("IoFail", out.unwrapErr().variant());
        }

        assertFalse(Files.exists(tempDir.resolve("evil.json")));
        try (Stream<Path> entries = Files.list(exportRoot)) {
            assertEquals(0L, entries.count());
        }
    }

    private static void assertZeroTmpFiles(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> tmpLeftovers = walk
                    .filter(p -> p.getFileName().toString().endsWith(".tmp")
                            || p.getFileName().toString().startsWith(".rosetta-"))
                    .toList();
            assertEquals(List.of(), tmpLeftovers, "mustLeaveZeroTmpFiles violated");
        }
    }
}
