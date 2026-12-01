package dev.rosetta.compiler.cli;

import dev.rosetta.compiler.RosettaCompiler;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import dev.rosetta.compiler.bridge.maven.ForeignRegistry;
import dev.rosetta.compiler.bridge.maven.MavenBridgeHarvester;
import dev.rosetta.compiler.bridge.npm.NpmBridgeHarvester;
import dev.rosetta.compiler.bridge.pypi.PypiBridgeHarvester;
import dev.rosetta.compiler.bridge.wit.WitBridgeHarvester;
import dev.rosetta.compiler.check.StaticChecker.CheckResult;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayRunner;
import dev.rosetta.runtime.diag.ReplayRunner.ReplayResult;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Command-line interface ({@code rosettac}) supporting {@code check}, {@code smt}, {@code fmt}, {@code patch},
 * {@code compile} (JVM Target #1 & WASM/WIT Target #2), {@code replay}, {@code index},
 * {@code slice}, {@code stub-maven}, and polyglot {@code stub <maven|npm|pypi|wasm:wit>}.
 */
public final class RosettaCli {

    private RosettaCli() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0) {
            err.println("Usage: rosettac <check|smt|fmt|patch|compile|replay|index|slice|stub|stub-maven> [args...]");
            return 2;
        }
        RosettaCompiler compiler = new RosettaCompiler();
        try {
            return switch (args[0]) {
                case "check" -> cmdCheck(compiler, args, out, err);
                case "smt" -> cmdSmt(compiler, args, out, err);
                case "fmt" -> cmdFmt(compiler, args, out, err);
                case "patch" -> cmdPatch(compiler, args, out, err);
                case "compile" -> cmdCompile(compiler, args, out, err);
                case "replay" -> cmdReplay(compiler, args, out, err);
                case "index" -> cmdIndex(compiler, args, out, err);
                case "slice" -> cmdSlice(compiler, args, out, err);
                case "stub" -> cmdStubPolyglot(args, out, err);
                case "stub-maven" -> cmdStubMaven(args, out, err);
                default -> {
                    err.println("Unknown command: " + args[0]);
                    yield 2;
                }
            };
        } catch (RosettaCompileException rex) {
            for (UnifiedDiagnosticEnvelope diag : rex.diagnostics()) {
                err.println(diag.toJsonLine());
            }
            return 1;
        } catch (Exception ex) {
            err.println("{\"stage\":\"CLI\",\"code\":\"BUG_INTERNAL\",\"origin\":\"rosettac\",\"cause\":{\"msg\":\""
                    + sanitize(ex.getMessage()) + "\"},\"slice\":{},\"expect\":[\"ok\",\"error\"],\"cap\":null,\"fix\":[]}");
            return 1;
        }
    }

    private static int cmdCheck(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 2) {
            err.println("Usage: rosettac check <file.ros>");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        String src = Files.readString(srcPath, StandardCharsets.UTF_8);
        CheckResult res = compiler.check(srcPath.getFileName().toString(), src);
        out.println("{\"status\":\"OK\",\"module\":\"" + res.hir().name()
                + "\",\"hash\":\"" + res.hir().digest().moduleHash()
                + "\",\"artifacts\":" + res.checkedArtifacts().size()
                + ",\"smtObligations\":" + res.smtObligations().size() + "}");
        return 0;
    }

    private static int cmdSmt(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 2) {
            err.println("Usage: rosettac smt <file.ros> [out.smt2]");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        String src = Files.readString(srcPath, StandardCharsets.UTF_8);
        CheckResult res = compiler.check(srcPath.getFileName().toString(), src);
        String smt2 = compiler.exportSmt2(srcPath.getFileName().toString(), src);
        if (args.length >= 3) {
            Path outPath = Path.of(args[2]);
            if (outPath.getParent() != null) {
                Files.createDirectories(outPath.getParent());
            }
            Files.writeString(outPath, smt2, StandardCharsets.UTF_8);
            out.println("{\"status\":\"SMT_PROVED\",\"module\":\"" + res.hir().name()
                    + "\",\"obligations\":" + res.smtObligations().size()
                    + ",\"smt2\":\"" + outPath.toAbsolutePath().toString().replace('\\', '/') + "\"}");
        } else {
            out.print(smt2);
        }
        return 0;
    }

    private static int cmdFmt(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 2) {
            err.println("Usage: rosettac fmt <file.ros> [--write]");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        String formatted = compiler.format(Files.readString(srcPath, StandardCharsets.UTF_8));
        if (args.length >= 3 && "--write".equals(args[2])) {
            Files.writeString(srcPath, formatted, StandardCharsets.UTF_8);
        } else {
            out.print(formatted);
        }
        return 0;
    }

    private static int cmdPatch(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 3) {
            err.println("Usage: rosettac patch <file.ros> <patches.ndjson> [out.ros]");
            return 2;
        }
        String base = Files.readString(Path.of(args[1]), StandardCharsets.UTF_8);
        String ndjson = Files.readString(Path.of(args[2]), StandardCharsets.UTF_8);
        PatchResult patched = compiler.patchAndCheck(base, ndjson);
        if (args.length >= 4) {
            Files.writeString(Path.of(args[3]), patched.canonicalSource(), StandardCharsets.UTF_8);
        } else {
            out.print(patched.canonicalSource());
        }
        return 0;
    }

    private static int cmdCompile(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length >= 5 && "--target".equals(args[1])) {
            String target = args[2];
            Path srcPath = Path.of(args[3]);
            Path outTarget = Path.of(args[4]);
            String src = Files.readString(srcPath, StandardCharsets.UTF_8);
            if ("wasm:wit".equals(target) || "js:esm".equals(target)) {
                CompiledWasmUnit unit = compiler.compileToWasmDir(srcPath.getFileName().toString(), src, outTarget);
                out.println("{\"status\":\"COMPILED\",\"target\":\"" + target
                        + "\",\"module\":\"" + unit.moduleName()
                        + "\",\"outDir\":\"" + outTarget.toAbsolutePath().toString().replace('\\', '/')
                        + "\",\"wasmBytes\":" + unit.wasmBytes().length + "}");
                return 0;
            }
            if ("jvm:21".equals(target) || "jvm:25".equals(target)) {
                CompiledJvmUnit unit = compiler.compileToJar(srcPath.getFileName().toString(), src, outTarget);
                out.println("{\"status\":\"COMPILED\",\"target\":\"" + target
                        + "\",\"module\":\"" + unit.moduleName()
                        + "\",\"jar\":\"" + outTarget.toAbsolutePath().toString().replace('\\', '/') + "\"}");
                return 0;
            }
            err.println("Unsupported target: " + target);
            return 2;
        }
        if (args.length < 3) {
            err.println("Usage: rosettac compile [--target <jvm:21|wasm:wit|js:esm>] <file.ros> <out.jar|outDir>");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        Path outJar = Path.of(args[2]);
        CompiledJvmUnit unit = compiler.compileToJar(
                srcPath.getFileName().toString(),
                Files.readString(srcPath, StandardCharsets.UTF_8),
                outJar
        );
        out.println("{\"status\":\"COMPILED\",\"module\":\"" + unit.moduleName()
                + "\",\"jar\":\"" + outJar.toAbsolutePath().toString().replace('\\', '/') + "\"}");
        return 0;
    }

    private static int cmdReplay(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws Exception {
        if (args.length < 3) {
            err.println("Usage: rosettac replay <file.ros> <capsule.json>");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        Path capPath = Path.of(args[2]);
        CompiledJvmUnit unit = compiler.compileToJvm(
                srcPath.getFileName().toString(),
                Files.readString(srcPath, StandardCharsets.UTF_8)
        );
        ReplayCapsule capsule = ReplayCapsule.fromJson(Files.readString(capPath, StandardCharsets.UTF_8));
        String artBinName = unit.artifactClassBinaryNames().get(capsule.artifact());
        if (artBinName == null) {
            err.println("Artifact not found in module: " + capsule.artifact());
            return 1;
        }
        ClassLoader cl = unit.createInMemoryClassLoader(RosettaCli.class.getClassLoader());
        ArtifactInvoker invoker = (ArtifactInvoker) cl.loadClass(artBinName).getField("INSTANCE").get(null);
        ReplayResult result = ReplayRunner.replay(invoker, capsule, unit.dagIndex());
        if (result.diagnostic() != null) {
            out.println(result.diagnostic().toJsonLine());
        } else {
            out.println("{\"status\":\"REPLAY_OK\",\"ms\":" + String.format(java.util.Locale.ROOT, "%.3f", result.durationMillis()) + "}");
        }
        return 0;
    }

    private static int cmdIndex(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 2) {
            err.println("Usage: rosettac index <file.ros>");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        String src = Files.readString(srcPath, StandardCharsets.UTF_8);
        out.print(compiler.buildRouteIndex(srcPath.getFileName().toString(), src));
        return 0;
    }

    private static int cmdSlice(RosettaCompiler compiler, String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length < 3) {
            err.println("Usage: rosettac slice <file.ros> <ArtifactName[,ArtifactName2...]>");
            return 2;
        }
        Path srcPath = Path.of(args[1]);
        String src = Files.readString(srcPath, StandardCharsets.UTF_8);
        List<String> targets = Arrays.stream(args[2].split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        out.print(compiler.extractVerticalSlice(srcPath.getFileName().toString(), src, targets));
        return 0;
    }

    private static int cmdStubPolyglot(String[] args, PrintStream out, PrintStream err) {
        if (args.length < 5) {
            err.println("Usage: rosettac stub <maven|npm|pypi|wasm:wit> <PortName> <coordinate> <path> [opsCsv]");
            return 2;
        }
        String eco = args[1];
        String portName = args[2];
        String coord = args[3];
        Path binaryPath = Path.of(args[4]);
        Set<String> ops = args.length >= 6 && !args[5].isBlank()
                ? new LinkedHashSet<>(Arrays.asList(args[5].split(",")))
                : Set.of();
        ForeignRegistry registry = switch (eco) {
            case "maven" -> new MavenBridgeHarvester();
            case "npm" -> new NpmBridgeHarvester();
            case "pypi" -> new PypiBridgeHarvester();
            case "wasm:wit", "wit" -> new WitBridgeHarvester();
            default -> null;
        };
        if (registry == null) {
            err.println("Unsupported ecosystem: " + eco);
            return 2;
        }
        PortDeclAst decl = registry.harvestPort(portName, coord, List.of(binaryPath), ops);
        out.print(registry.renderStub(decl));
        return 0;
    }

    private static int cmdStubMaven(String[] args, PrintStream out, PrintStream err) {
        if (args.length < 4) {
            err.println("Usage: rosettac stub-maven <PortName> <coordinate> <jar-or-class-path> [opsCsv]");
            return 2;
        }
        String portName = args[1];
        String coord = args[2];
        Path binaryPath = Path.of(args[3]);
        Set<String> ops = args.length >= 5 && !args[4].isBlank()
                ? new LinkedHashSet<>(Arrays.asList(args[4].split(",")))
                : Set.of();
        MavenBridgeHarvester harvester = new MavenBridgeHarvester();
        PortDeclAst decl = harvester.harvestPort(portName, coord, List.of(binaryPath), ops);
        out.print(harvester.renderStub(decl));
        return 0;
    }

    private static String sanitize(String s) {
        return s == null ? "error" : s.replace('"', '\'').replace('\n', ' ').replace('\r', ' ');
    }
}
