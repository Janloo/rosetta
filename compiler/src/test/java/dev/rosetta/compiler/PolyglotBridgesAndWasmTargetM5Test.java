package dev.rosetta.compiler;

import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.wasm.WasmCapabilityVerifier;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import dev.rosetta.compiler.bridge.npm.NpmBridgeHarvester;
import dev.rosetta.compiler.bridge.pypi.PypiBridgeHarvester;
import dev.rosetta.compiler.bridge.wit.WitBridgeHarvester;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.lir.LirModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolyglotBridgesAndWasmTargetM5Test {

    private final RosettaCompiler compiler = new RosettaCompiler();

    @Test
    void npmPypiAndWitBridgeHarvestersProjectSanitizedRosettaPorts(@TempDir Path tempDir) throws Exception {
        // 1. npm .d.ts harvester
        String dts = """
                export declare function renderMarkdown(src: string, strict?: boolean): Promise<Uint8Array>;
                export function findSlug(id: string): string | null;
                export function ignoredOp(x: number): void;
                """;
        Path dtsFile = tempDir.resolve("marked.d.ts");
        Files.writeString(dtsFile, dts, StandardCharsets.UTF_8);

        NpmBridgeHarvester npm = new NpmBridgeHarvester();
        assertEquals("npm", npm.ecosystem());
        PortDeclAst npmPort = npm.harvestPort("MarkdownLib", "marked@15.0.0", List.of(dtsFile), Set.of("renderMarkdown", "findSlug"));
        String npmStub = npm.renderStub(npmPort);
        assertTrue(npmStub.contains("port MarkdownLib from \"npm:marked@15.0.0\""));
        assertTrue(npmStub.contains("op renderMarkdown(src: str, strict: opt[bool]) -> bytes ! ExtErr(kind: str, msg: str)"));
        assertTrue(npmStub.contains("op findSlug(id: str) -> opt[str] ! ExtErr(kind: str, msg: str)"));
        assertFalse(npmStub.contains("ignoredOp"));

        // 2. PyPI .pyi harvester
        String pyi = """
                from typing import Optional
                def compute_score(text: str, weight: float = 1.0, locale: Optional[str] = None) -> int | None: ...
                def _private_helper(x: str) -> str: ...
                """;
        Path pyiFile = tempDir.resolve("nlp.pyi");
        Files.writeString(pyiFile, pyi, StandardCharsets.UTF_8);

        PypiBridgeHarvester pypi = new PypiBridgeHarvester();
        assertEquals("pypi", pypi.ecosystem());
        PortDeclAst pyPort = pypi.harvestPort("NlpLib", "spacy-lite==1.2.0", List.of(pyiFile), Set.of());
        String pyStub = pypi.renderStub(pyPort);
        assertTrue(pyStub.contains("port NlpLib from \"pypi:spacy-lite==1.2.0\""));
        assertTrue(pyStub.contains("op compute_score(text: str, weight: dec, locale: opt[str]) -> opt[int] ! ExtErr(kind: str, msg: str)"));
        assertFalse(pyStub.contains("_private_helper"));

        // 3. WIT .wit harvester
        String wit = """
                package acme:pdf@0.2.0;
                interface renderer {
                  render-pdf: func(html-body: string, page-limit: option<u32>) -> result<list<u8>, string>;
                }
                """;
        Path witFile = tempDir.resolve("renderer.wit");
        Files.writeString(witFile, wit, StandardCharsets.UTF_8);

        WitBridgeHarvester witHarv = new WitBridgeHarvester();
        assertEquals("wasm:wit", witHarv.ecosystem());
        PortDeclAst witPort = witHarv.harvestPort("PdfWasm", "acme:pdf@0.2.0", List.of(witFile), Set.of());
        String witStub = witHarv.renderStub(witPort);
        assertTrue(witStub.contains("port PdfWasm from \"wasm:wit:acme:pdf@0.2.0\""));
        assertTrue(witStub.contains("op renderPdf(htmlBody: str, pageLimit: opt[int]) -> bytes ! ExtErr(kind: str, msg: str)"));

        // Every harvested stub must parse and type-check cleanly inside a Rosetta module!
        String moduleSrc = "module bridge_test\n\n" + npmStub + "\n" + pyStub + "\n" + witStub + """

                artifact Health.Check [Http] -> HttpOut {
                  on http GET "/health"
                  emit Http.reply(200, {status: "UP"})
                }
                """;
        assertEquals(1, compiler.check("bridge_test.ros", moduleSrc).checkedArtifacts().size());

        // CLI rosettac stub <npm|pypi|wasm:wit>
        for (String[] cliArgs : List.of(
                new String[]{"stub", "npm", "MdPort", "marked@15", dtsFile.toString(), "renderMarkdown"},
                new String[]{"stub", "pypi", "PyPort", "nlp==1.0", pyiFile.toString()},
                new String[]{"stub", "wasm:wit", "WitPort", "acme:pdf@0.2", witFile.toString()}
        )) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = RosettaCli.run(cliArgs, new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8));
            assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("port " + cliArgs[2]));
        }
    }

    @Test
    void wasmWitBackendProducesV8ValidatedBinaryIdenticalDagIndexAndEnforcesCapabilities(@TempDir Path tempDir) throws Exception {
        String ros = """
                module wasm_demo

                schema PingRes {
                  status: str(1..8)
                }

                artifact Health.Check [Http] -> HttpOut {
                  on http GET "/health"
                  emit Http.reply(200, {status: "UP"})
                }

                topology EdgeWasm {
                  target "wasm:wit"
                  serve [Health.Check]
                  bind Http = JvmHttp()
                }
                """;
        CompiledJvmUnit jvmUnit = compiler.compileToJvm("wasm_demo.ros", ros);
        CompiledWasmUnit wasmUnit = compiler.compileToWasm("wasm_demo.ros", ros);

        // Cross-target EU AI Act Art. 15 determinism: identical DagIndex JSON & Merkle hashes!
        assertEquals(jvmUnit.dagIndex().toJson(), wasmUnit.dagIndex().toJson());
        assertTrue(wasmUnit.witSource().contains("import port-http;"));
        assertFalse(wasmUnit.witSource().contains("import port-fs;"));
        assertFalse(wasmUnit.witSource().contains("import port-db;"));

        Path outDir = tempDir.resolve("wasm-out");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Path rosFile = tempDir.resolve("wasm_demo.ros");
        Files.writeString(rosFile, ros, StandardCharsets.UTF_8);
        int code = RosettaCli.run(
                new String[]{"compile", "--target", "wasm:wit", rosFile.toString(), outDir.toString()},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(outDir.resolve("wasm-demo.wasm")));
        assertTrue(Files.isRegularFile(outDir.resolve("wasm-demo.wit")));
        assertTrue(Files.isRegularFile(outDir.resolve("adapter.mjs")));

        // Real V8 WebAssembly.validate + adapter.mjs instantiation & sanitizeExtCall execution via Node!
        Path wasmPath = outDir.resolve("wasm-demo.wasm").toAbsolutePath();
        Path adapterPath = outDir.resolve("adapter.mjs").toAbsolutePath();
        String nodeScript = """
                import fs from 'node:fs';
                import { pathToFileURL } from 'node:url';
                const bytes = fs.readFileSync(process.argv[1]);
                if (!WebAssembly.validate(bytes)) throw new Error('WASM_INVALID');
                const mod = await import(pathToFileURL(process.argv[2]).href);
                const inst = await mod.instantiateRosetta(bytes);
                if (inst.artifactCount() !== 1) throw new Error('BAD_COUNT:' + inst.artifactCount());
                const ret = inst.exports.artifact_Health_Check(0, 42);
                if (ret !== 42n) throw new Error('BAD_RET:' + ret);
                const sNull = mod.sanitizeExtCall('npm:x', 'f', () => null);
                if (!sNull.ok || sNull.value.kind !== 'None') throw new Error('BAD_NULL_SANITIZE');
                const sErr = mod.sanitizeExtCall('npm:x', 'f', () => { throw new TypeError('boom\\nstack'); });
                if (sErr.ok || sErr.variant !== 'ExtErr' || sErr.fields.msg.includes('\\n')) throw new Error('BAD_ERR_SANITIZE');
                console.log('V8_WASM_OK');
                """;
        Process p = new ProcessBuilder("node", "--input-type=module", "-e", nodeScript,
                wasmPath.toString(), adapterPath.toString()).redirectErrorStream(true).start();
        String nodeOut = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "Node V8 WASM validation failed:\n" + nodeOut);
        assertTrue(nodeOut.contains("V8_WASM_OK"), nodeOut);

        // Negative test: WasmCapabilityVerifier rejects undeclared WIT import or ambient JS token
        LirModule lir = compiler.lowerToLir("wasm_demo.ros", ros);
        CompiledWasmUnit badWit = new CompiledWasmUnit(
                wasmUnit.moduleName(),
                wasmUnit.witSource().replace("import port-http;", "import port-http;\n  import wasi:filesystem/preopens;"),
                wasmUnit.watSource(), wasmUnit.wasmBytes(), wasmUnit.jsAdapterSource(), wasmUnit.dagIndex(), wasmUnit.ddlSql());
        assertFalse(WasmCapabilityVerifier.inspect(badWit, lir).isEmpty());

        CompiledWasmUnit badJs = new CompiledWasmUnit(
                wasmUnit.moduleName(),
                wasmUnit.witSource(), wasmUnit.watSource(), wasmUnit.wasmBytes(),
                wasmUnit.jsAdapterSource() + "\nimport fs from 'node:fs';\n",
                wasmUnit.dagIndex(), wasmUnit.ddlSql());
        assertFalse(WasmCapabilityVerifier.inspect(badJs, lir).isEmpty());
    }

    @Test
    void staticCheckerRejectsQueryPiiAndUnsupportedTarget() {
        String badQueryPii = """
                module bad_q

                @table("users")
                schema User {
                  @pk id: uuid,
                  @pii email: str(3..120)
                }

                artifact User.Find [Http] -> HttpOut {
                  on http GET "/users"
                  em = Http.bind[str(3..120)]("query.email")
                    | BadRequest(msg) -> Http.fail(400, "BAD", "CONTRACT", msg, [])
                    | Invalid(errors) -> Http.fail(422, "VAL", "VALIDATION", "bad", errors)
                  emit Http.reply(200, {ok: true})
                }
                """;
        RosettaCompileException ex1 = assertThrows(RosettaCompileException.class,
                () -> compiler.check("bad_q.ros", badQueryPii));
        assertEquals("URL_SENSITIVE_FIELD", ex1.diagnostics().get(0).code());

        String badTarget = """
                module bad_t

                artifact Health.Check [Http] -> HttpOut {
                  on http GET "/health"
                  emit Http.reply(200, {status: "UP"})
                }

                topology Bad {
                  target "cobol:85"
                  serve [Health.Check]
                }
                """;
        assertThrows(RosettaCompileException.class, () -> compiler.check("bad_t.ros", badTarget));
    }
}
