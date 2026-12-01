package dev.rosetta.compiler;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.SchemaDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.backend.jvm.AsmClassfileBackend;
import dev.rosetta.compiler.backend.jvm.CapabilityBytecodeVerifier;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.backend.jvm.UberJarPackager;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend;
import dev.rosetta.compiler.backend.wasm.WasmWitBackend.CompiledWasmUnit;
import dev.rosetta.compiler.check.StaticChecker;
import dev.rosetta.compiler.check.StaticChecker.CheckResult;
import dev.rosetta.compiler.hash.MerkleHasher;
import dev.rosetta.compiler.hir.HirLowerer;
import dev.rosetta.compiler.hir.HirModule;
import dev.rosetta.compiler.lir.LirModule;
import dev.rosetta.compiler.mir.MirModule;
import dev.rosetta.compiler.patch.NodePatchEngine;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.compiler.smt.DeterministicSmtSolver;
import dev.rosetta.compiler.smt.SmtLib2Emitter;
import dev.rosetta.compiler.syntax.CanonicalFormatter;
import dev.rosetta.compiler.syntax.RosettaParser;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Memoized end-to-end Rosetta compiler facade supporting Target #1 ({@code jvm:21}) and
 * Target #2 ({@code wasm:wit} / {@code js:esm}), Salsa-style content-addressed caching,
 * compile-time SMT-LIB2 export, Tier-0 route indexing, and {@code O(1)} vertical-slice extraction.
 */
public final class RosettaCompiler {

    private static final Pattern IDENT_PATTERN = Pattern.compile("\\b[A-Za-z_][A-Za-z0-9_]*\\b");

    private final ClassfileBackend jvmBackend;
    private final WasmWitBackend wasmBackend;
    private final Map<String, CheckResult> memoizedChecks = new ConcurrentHashMap<>();
    private final Map<String, CompiledJvmUnit> memoizedUnits = new ConcurrentHashMap<>();

    public RosettaCompiler() {
        this(new AsmClassfileBackend(), new WasmWitBackend());
    }

    public RosettaCompiler(ClassfileBackend jvmBackend) {
        this(jvmBackend, new WasmWitBackend());
    }

    public RosettaCompiler(ClassfileBackend jvmBackend, WasmWitBackend wasmBackend) {
        this.jvmBackend = Objects.requireNonNull(jvmBackend, "jvmBackend");
        this.wasmBackend = Objects.requireNonNull(wasmBackend, "wasmBackend");
    }

    public ModuleAst parse(String sourceName, String source) {
        return RosettaParser.parse(sourceName, source);
    }

    public String format(String source) {
        ModuleAst ast = RosettaParser.parse("fmt", source);
        return CanonicalFormatter.format(ast);
    }

    public PatchResult patchAndCheck(String baseSource, String ndjsonPatches) {
        PatchResult patched = NodePatchEngine.applyNdjson(baseSource, ndjsonPatches);
        checkModule(patched.module());
        return patched;
    }

    public CheckResult check(String sourceName, String source) {
        ModuleAst ast = RosettaParser.parse(sourceName, source);
        return checkModule(ast);
    }

    public CheckResult checkWithCustomSmtSolver(String sourceName, String source, DeterministicSmtSolver solver) {
        ModuleAst ast = RosettaParser.parse(sourceName, source);
        HirModule hir = HirLowerer.lower(ast);
        return StaticChecker.check(hir, solver);
    }

    public CheckResult checkModule(ModuleAst ast) {
        String merkleKey = MerkleHasher.hashModule(ast).moduleHash();
        return memoizedChecks.computeIfAbsent(merkleKey, k -> {
            HirModule hir = HirLowerer.lower(ast);
            return StaticChecker.check(hir);
        });
    }

    public String exportSmt2(String sourceName, String source) {
        CheckResult checked = check(sourceName, source);
        return SmtLib2Emitter.emitModuleBundle(checked.hir().name(), checked.smtObligations());
    }

    public LirModule lowerToLir(String sourceName, String source) {
        CheckResult checked = check(sourceName, source);
        MirModule mir = MirModule.lower(checked);
        return LirModule.lower(mir);
    }

    public CompiledJvmUnit compileToJvm(String sourceName, String source) {
        ModuleAst ast = RosettaParser.parse(sourceName, source);
        String merkleKey = MerkleHasher.hashModule(ast).moduleHash();
        return memoizedUnits.computeIfAbsent(merkleKey, k -> {
            CheckResult checked = checkModule(ast);
            MirModule mir = MirModule.lower(checked);
            LirModule lir = LirModule.lower(mir);
            CompiledJvmUnit unit = jvmBackend.emit(lir);
            CapabilityBytecodeVerifier.verifyArtifactClasses(unit.artifactClassBytes());
            return unit;
        });
    }

    public CompiledJvmUnit compileToJar(String sourceName, String source, Path outputJar) {
        CompiledJvmUnit unit = compileToJvm(sourceName, source);
        UberJarPackager.packageJar(unit, outputJar);
        return unit;
    }

    public CompiledWasmUnit compileToWasm(String sourceName, String source) {
        LirModule lir = lowerToLir(sourceName, source);
        return wasmBackend.emit(lir);
    }

    public CompiledWasmUnit compileToWasmDir(String sourceName, String source, Path outDir) throws IOException {
        CompiledWasmUnit unit = compileToWasm(sourceName, source);
        unit.writeToDirectory(outDir);
        return unit;
    }

    /**
     * Emits a compact Tier-0 Route & Artifact Index (~8-12 tokens per endpoint) for sub-linear AI discovery.
     */
    public String buildRouteIndex(String sourceName, String source) {
        ModuleAst ast = RosettaParser.parse(sourceName, source);
        MerkleHasher.ModuleMerkleDigest digest = MerkleHasher.hashModule(ast);
        StringBuilder sb = new StringBuilder();
        sb.append("module ").append(ast.name()).append(" ").append(shortHash(digest.moduleHash())).append('\n');
        for (ArtifactDeclAst art : ast.artifacts()) {
            String trigger = (art.trigger() instanceof TriggerAst.HttpTrigger http)
                    ? http.method() + " " + http.pathPattern()
                    : "call";
            sb.append(trigger)
                    .append(" -> ")
                    .append(art.qualifiedName())
                    .append(" [").append(String.join(",", art.capabilities())).append("] ")
                    .append(shortHash(digest.artifactHash(art.qualifiedName())))
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * Extracts the exact {@code O(1)} vertical slice for one or more target artifacts:
     * target artifact declarations + transitive closure of referenced policies, schemas, and custom ports.
     */
    public String extractVerticalSlice(String sourceName, String source, List<String> targetArtifacts) {
        ModuleAst ast = RosettaParser.parse(sourceName, source);
        Set<String> targetSet = new LinkedHashSet<>(targetArtifacts);
        List<ArtifactDeclAst> selectedArts = new ArrayList<>();
        for (ArtifactDeclAst art : ast.artifacts()) {
            if (targetSet.contains(art.qualifiedName())) {
                selectedArts.add(art);
            }
        }
        if (selectedArts.isEmpty()) {
            throw new IllegalArgumentException("No matching artifacts found: " + targetArtifacts);
        }

        Map<String, SchemaDeclAst> schemaByName = new LinkedHashMap<>();
        for (SchemaDeclAst s : ast.schemas()) {
            schemaByName.put(s.name(), s);
        }
        Map<String, PortDeclAst> portByName = new LinkedHashMap<>();
        for (PortDeclAst p : ast.ports()) {
            portByName.put(p.name(), p);
        }
        Map<String, PolicyDeclAst> policyByName = new LinkedHashMap<>();
        for (PolicyDeclAst pol : ast.policies()) {
            policyByName.put(pol.name(), pol);
        }

        Set<String> neededSchemas = new LinkedHashSet<>();
        Set<String> neededPorts = new LinkedHashSet<>();
        Set<String> neededPolicies = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();

        for (ArtifactDeclAst art : selectedArts) {
            for (String cap : art.capabilities()) {
                if (portByName.containsKey(cap)) {
                    neededPorts.add(cap);
                }
            }
            for (PolicyRefAst uref : art.usedPolicies()) {
                if (policyByName.containsKey(uref.policyName())) {
                    neededPolicies.add(uref.policyName());
                }
            }
            for (NodeDeclAst n : art.nodes()) {
                for (PolicyRefAst nref : n.policyRefs()) {
                    if (policyByName.containsKey(nref.policyName())) {
                        neededPolicies.add(nref.policyName());
                    }
                }
            }
            String artText = CanonicalFormatter.format(
                    new ModuleAst(ast.name(), List.of(), List.of(), List.of(), List.of(art), List.of()));
            Matcher m = IDENT_PATTERN.matcher(artText);
            while (m.find()) {
                String tok = m.group();
                if (schemaByName.containsKey(tok) && neededSchemas.add(tok)) {
                    queue.add(tok);
                }
            }
        }

        for (String polName : neededPolicies) {
            PolicyDeclAst polDecl = policyByName.get(polName);
            String polText = CanonicalFormatter.format(
                    new ModuleAst(ast.name(), List.of(), List.of(), List.of(polDecl), List.of(), List.of()));
            Matcher m = IDENT_PATTERN.matcher(polText);
            while (m.find()) {
                String tok = m.group();
                if (schemaByName.containsKey(tok) && neededSchemas.add(tok)) {
                    queue.add(tok);
                }
            }
        }

        while (!queue.isEmpty()) {
            String sName = queue.removeFirst();
            SchemaDeclAst sDecl = schemaByName.get(sName);
            String sText = CanonicalFormatter.format(
                    new ModuleAst(ast.name(), List.of(sDecl), List.of(), List.of(), List.of(), List.of()));
            Matcher m = IDENT_PATTERN.matcher(sText);
            while (m.find()) {
                String tok = m.group();
                if (schemaByName.containsKey(tok) && neededSchemas.add(tok)) {
                    queue.add(tok);
                }
            }
        }

        List<SchemaDeclAst> orderedSchemas = ast.schemas().stream()
                .filter(s -> neededSchemas.contains(s.name()))
                .toList();
        List<PortDeclAst> orderedPorts = ast.ports().stream()
                .filter(p -> neededPorts.contains(p.name()))
                .toList();
        List<PolicyDeclAst> orderedPolicies = ast.policies().stream()
                .filter(pol -> neededPolicies.contains(pol.name()))
                .toList();

        return CanonicalFormatter.format(
                new ModuleAst(ast.name(), orderedSchemas, orderedPorts, orderedPolicies, selectedArts, List.of()));
    }

    private static String shortHash(String hash) {
        if (hash == null) return "h:0";
        int colon = hash.indexOf(':');
        String hex = colon >= 0 ? hash.substring(colon + 1) : hash;
        return "h:" + (hex.length() > 8 ? hex.substring(0, 8) : hex);
    }

    public int cachedQueryCount() {
        return memoizedChecks.size();
    }
}
