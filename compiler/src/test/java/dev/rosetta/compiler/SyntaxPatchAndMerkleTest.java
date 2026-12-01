package dev.rosetta.compiler;

import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.hash.MerkleHasher;
import dev.rosetta.compiler.hash.MerkleHasher.ModuleMerkleDigest;
import dev.rosetta.compiler.patch.NodePatchEngine;
import dev.rosetta.compiler.patch.NodePatchEngine.PatchResult;
import dev.rosetta.compiler.syntax.CanonicalFormatter;
import dev.rosetta.compiler.syntax.GbnfGrammar;
import dev.rosetta.compiler.syntax.RosettaParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyntaxPatchAndMerkleTest {

    private static String readResource(String path) throws IOException {
        try (InputStream in = SyntaxPatchAndMerkleTest.class.getResourceAsStream(path)) {
            Objects.requireNonNull(in, "Missing test resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void minimalServiceRoundTripsByteForByteWithLfLineEndings() throws IOException {
        byte[] rawBytes;
        try (InputStream in = SyntaxPatchAndMerkleTest.class.getResourceAsStream("/fixtures/valid/minimal_service.ros")) {
            rawBytes = Objects.requireNonNull(in).readAllBytes();
        }
        String rawText = new String(rawBytes, StandardCharsets.UTF_8);
        ModuleAst parsed = RosettaParser.parse("minimal_service.ros", rawText);
        String formatted = CanonicalFormatter.format(parsed);

        assertEquals(-1, formatted.indexOf('\r'), "Canonical format must use LF only");
        assertEquals(rawText, formatted);
        assertArrayEquals(rawBytes, formatted.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void nodePatchEngineAppliesAllNdjsonOperationsAndReTypechecksCleanly() throws IOException {
        String baseSource = readResource("/fixtures/valid/minimal_service.ros");
        String ndjson = readResource("/fixtures/patches/mnt_sample.ndjson");

        RosettaCompiler compiler = new RosettaCompiler();
        PatchResult patched = compiler.patchAndCheck(baseSource, ndjson);

        assertEquals(8, patched.appliedOps());
        assertTrue(patched.canonicalSource().contains("currency: str(3..3, ~\"^(EUR|USD|GBP)$\") = \"EUR\""));
        assertTrue(patched.canonicalSource().contains("title: str(1..160, ~\"^.*\\\\S.*$\")"));
        assertTrue(patched.canonicalSource().contains("defaultCurrency = \"EUR\""));
        assertTrue(patched.canonicalSource().contains("else UpdateRejected"));
        assertTrue(patched.canonicalSource().contains("\"RENDER_UNAVAILABLE\""));
        assertTrue(!patched.canonicalSource().contains("g_legacy"));
        assertTrue(patched.canonicalSource().contains("FixedClock(\"2026-11-24T12:00:00Z\")"));

        // Also test remove_schema_field and before-anchor insertion
        String extraPatches = """
                {"op":"add_schema_field","schema":"HealthRes","field":"tempField","type":"int","default":"0","annotations":["@pseudo"]}
                {"op":"remove_schema_field","schema":"HealthRes","field":"tempField"}
                {"op":"add_node","artifact":"Health.Check","before":"res","node":"tag","expr":"\\"OK\\""}
                """;
        PatchResult patched2 = compiler.patchAndCheck(patched.canonicalSource(), extraPatches);
        assertEquals(3, patched2.appliedOps());
        assertEquals(patched2.canonicalSource(), compiler.format(patched2.canonicalSource()));
    }

    @Test
    void grammarLoadsAndValidatesAllRulesAndRichConstructsRoundTrip() {
        GbnfGrammar grammar = GbnfGrammar.loadDefault();
        assertTrue(grammar.hasRule("root"));
        assertTrue(grammar.hasRule("artifact-block"));
        assertTrue(grammar.hasRule("topology-block"));
        assertTrue(grammar.rules().size() >= 30);

        assertThrows(IllegalStateException.class,
                () -> GbnfGrammar.parse("root ::= missing-rule\n"));

        String richModule = """
                module rich_constructs

                schema TagMap = map[str, str]

                schema AuditEvent = union { Created(id: uuid), Deleted(reason: str) }

                artifact Math.Compute [Clock] -> int {
                  on call(x: int, flag: bool)
                  req x >= 0
                  t = Clock.now()
                  nums = [1, 2, 3]
                  fnDouble = fn(v: int) -> v * 2
                  val = if flag && !(x == 0) then (x + 10) - 2 else 0
                  emit val
                }
                """;
        RosettaCompiler compiler = new RosettaCompiler();
        String formatted = compiler.format(richModule);
        assertEquals(formatted, compiler.format(formatted));
        compiler.check("rich_constructs.ros", formatted);

        // Incremental Salsa check must hit cache in well under 50 ms
        long t0 = System.nanoTime();
        compiler.check("rich_constructs.ros", formatted);
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(elapsedMs < 50.0, "Incremental memoized check exceeded 50 ms: " + elapsedMs);
        assertTrue(compiler.cachedQueryCount() >= 1);
    }

    @Test
    void merkleHasherIsDeterministicAndSensitiveToSemanticMutations() throws IOException {
        String baseSource = readResource("/fixtures/valid/minimal_service.ros");
        ModuleAst ast1 = RosettaParser.parse(baseSource);
        ModuleAst ast2 = RosettaParser.parse(baseSource);

        ModuleMerkleDigest d1 = MerkleHasher.hashModule(ast1);
        ModuleMerkleDigest d2 = MerkleHasher.hashModule(ast2);
        assertEquals(d1.moduleHash(), d2.moduleHash());
        assertTrue(d1.moduleHash().startsWith("sha256:"));
        assertTrue(d1.toCompactStub().contains("artifact Item.Create @ sha256:"));

        PatchResult mutated = NodePatchEngine.applyNdjson(
                ast1,
                "{\"op\":\"add_node\",\"artifact\":\"Health.Check\",\"after\":\"now\",\"node\":\"extra\",\"expr\":\"1\"}"
        );
        assertNotEquals(d1.moduleHash(), mutated.digest().moduleHash());
        assertNotEquals(d1.artifactHash("Health.Check"), mutated.digest().artifactHash("Health.Check"));
        // Unrelated artifact Item.Create keeps the exact same Merkle hash (early cutoff!)
        assertEquals(d1.artifactHash("Item.Create"), mutated.digest().artifactHash("Item.Create"));
    }
}
