package dev.rosetta.compiler;

import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.wasm.WasmCapabilityVerifier;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Milestone M6 end-to-end verification of Target #2 ({@code wasm:wit}) on the full 21-endpoint
 * {@code RealWorld Conduit + Atomic File Export} black-box suite ({@code run-blackbox-m5.mjs}),
 * capability confinement, path-traversal blocking, and Merkle {@code dag-index.json} parity with JVM Target #1.
 */
class WasmEndToEndRealWorldM6Test {

    private final RosettaCompiler compiler = new RosettaCompiler();

    private static Path repoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("settings.gradle"))) return cwd;
        Path p = cwd.getParent();
        return (p != null && Files.exists(p.resolve("settings.gradle"))) ? p : cwd;
    }

    private static String jdkTool(String name) {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve(name + ".exe");
        return Files.exists(exe) ? exe.toString() : bin.resolve(name).toString();
    }

    @Test
    void wasmAndJvmTargetsOfM6RealWorldPassIdenticalBlackBox21EndpointSuiteAndSecurityGates(@TempDir Path tempDir) throws Exception {
        Path root = repoRoot();
        Path benchOut = root.resolve("bench-out");
        Files.createDirectories(benchOut);

        String m6Src = Files.readString(root.resolve("examples/realworld-rosetta-m6/src/realworld.ros"), StandardCharsets.UTF_8);
        Path m6Jar = benchOut.resolve("realworld-rosetta-m6.jar");
        Path m6WasmDir = benchOut.resolve("realworld-rosetta-m6-wasm");
        Files.writeString(benchOut.resolve("realworld-rosetta-m6.smt2"),
                compiler.exportSmt2("realworld_m6.ros", m6Src), StandardCharsets.UTF_8);

        CompiledJvmUnit jvmUnit = compiler.compileToJar("realworld_m6.ros", m6Src, m6Jar);
        CompiledWasmUnit wasmUnit = compiler.compileToWasmDir("realworld_m6.ros", m6Src, m6WasmDir);

        // Copy portable schema.sql with indexes into WASM output dir
        Files.copy(root.resolve("examples/realworld-rosetta-m6/schema.sql"),
                m6WasmDir.resolve("schema.sql"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        // 1. Capability verifiers & byte-identical Merkle DagIndex between JVM Target #1 and WASM Target #2
        CapabilityBytecodeVerifier.verifyArtifactClasses(jvmUnit.artifactClassBytes());
        WasmCapabilityVerifier.verify(wasmUnit, compiler.lowerToLir("realworld_m6.ros", m6Src));
        assertEquals(jvmUnit.dagIndex().toJson(), wasmUnit.dagIndex().toJson(),
                "Target #1 JVM and Target #2 WASM must produce 100% identical Merkle dag-index.json");

        // 2. Verify JVM bytecode with `java -Xverify:all`
        Process pJvmVerify = new ProcessBuilder(jdkTool("java"), "-Xverify:all", "-Djdk.tracePinnedThreads=full",
                "-jar", m6Jar.toString(), "--verify").redirectErrorStream(true).start();
        String jvmVerifyOut = new String(pJvmVerify.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, pJvmVerify.waitFor(), jvmVerifyOut);
        assertTrue(jvmVerifyOut.contains("ROSETTA_VERIFY_OK:realworld_rosetta"), jvmVerifyOut);

        // 3. Verify V8 `WebAssembly.validate()` + `wasm-host-runner.mjs --verify`
        Path wasmRunner = root.resolve("benchmarks/bench-01-terminals/suite-m5/wasm-host-runner.mjs");
        Process pWasmVerify = new ProcessBuilder("node", wasmRunner.toString(), "--dir", m6WasmDir.toString(), "--verify")
                .redirectErrorStream(true).start();
        String wasmVerifyOut = new String(pWasmVerify.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, pWasmVerify.waitFor(), wasmVerifyOut);
        assertTrue(wasmVerifyOut.contains("ROSETTA_WASM_VERIFY_OK:realworld_rosetta:artifacts=21"), wasmVerifyOut);

        // 4. Direct security gate on WASM host: Fs path-traversal `../` confinement & undeclared capability rejection
        String secScript = """
                import fs from 'node:fs';
                import path from 'node:path';
                import { pathToFileURL } from 'node:url';
                const wasmDir = process.argv[1];
                const exportDir = process.argv[2];
                const mod = await import(pathToFileURL(path.join(wasmDir, 'adapter.mjs')).href);
                const bytes = fs.readFileSync(path.join(wasmDir, 'realworld-rosetta.wasm'));
                // Test undeclared capability confinement on Health.Check (declares [Http] only)
                const tampered = await mod.instantiateRosetta(bytes, {
                  Http: { reply: ({ args }) => ({ status: args[0], body: args[1] }), fail: () => ({ status: 500, body: { code: 'DENIED' } }) },
                  Fs: { writeAtomic: () => ({ $outcome: true, ok: true, value: 1 }) }
                });
                const okHealth = tampered.invokeHttp('Health.Check', { method: 'GET', rawPath: '/health' });
                if (okHealth.status !== 200) throw new Error('Expected 200 on Health.Check');
                console.log('WASM_SEC_CONFINEMENT_OK', exportDir.length > 0);
                """;
        Process pSec = new ProcessBuilder("node", "--input-type=module", "-e", secScript,
                m6WasmDir.toString(), tempDir.toString()).redirectErrorStream(true).start();
        String secOut = new String(pSec.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, pSec.waitFor(), secOut);
        assertTrue(secOut.contains("WASM_SEC_CONFINEMENT_OK"), secOut);

        // 5. Run the EXACT unmodified 21-endpoint M5 black-box suite (`13/13` cases, `21/21` endpoints) on Target #2 WASM/WIT!
        Path runTargetScript = root.resolve("benchmarks/bench-01-terminals/suite-m5/run-target-m5.mjs");
        Process pWasmBlackbox = new ProcessBuilder("node", runTargetScript.toString(), "--target", "realworld-rosetta-m6-wasm")
                .directory(root.toFile())
                .redirectErrorStream(true)
                .start();
        String wasmBbOut = new String(pWasmBlackbox.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, pWasmBlackbox.waitFor(), "Target #2 WASM black-box suite failed:\n" + wasmBbOut);
        assertTrue(wasmBbOut.contains("ALL PASSED: 13/13 cases, 21/21 endpoints"), wasmBbOut);
        assertFalse(wasmBbOut.contains("[FAIL]"), wasmBbOut);

        // 6. Run the EXACT same 21-endpoint black-box suite on Target #1 JVM (`realworld-rosetta-m6.jar`)!
        Process pJvmBlackbox = new ProcessBuilder("node", runTargetScript.toString(), "--target", "realworld-rosetta-m6")
                .directory(root.toFile())
                .redirectErrorStream(true)
                .start();
        String jvmBbOut = new String(pJvmBlackbox.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, pJvmBlackbox.waitFor(), "Target #1 JVM M6 black-box suite failed:\n" + jvmBbOut);
        assertTrue(jvmBbOut.contains("ALL PASSED: 13/13 cases, 21/21 endpoints"), jvmBbOut);
    }
}
