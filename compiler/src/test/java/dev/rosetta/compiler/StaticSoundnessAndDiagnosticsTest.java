package dev.rosetta.compiler;

import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticSoundnessAndDiagnosticsTest {

    private final RosettaCompiler compiler = new RosettaCompiler();

    private static String readFixture(String name) throws IOException {
        try (InputStream in = StaticSoundnessAndDiagnosticsTest.class.getResourceAsStream("/fixtures/invalid/" + name)) {
            Objects.requireNonNull(in, "Missing invalid fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "dag_cycle.ros,              TYPE,   DAG_CYCLE,               Calc.Loop#n1",
            "undeclared_port.ros,        EFFECT, CAPABILITY_DENIED,       Report.Export#written",
            "unhandled_error.ros,        EFFECT, UNHANDLED_ERROR_VARIANT, Note.Create#saved",
            "url_pii_leak.ros,           TYPE,   URL_SENSITIVE_FIELD,     Patient.Search#q",
            "static_refinement_fail.ros, SMT,    INVARIANT,               Invoice.CreateInvalid#saved"
    })
    void rejectsAllFiveInvalidFixturesWithCompactUnifiedEnvelope(
            String fixtureFile,
            String expectedStage,
            String expectedCode,
            String expectedOriginPrefix
    ) throws IOException {
        String src = readFixture(fixtureFile);
        RosettaCompileException ex = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check(fixtureFile, src)
        );
        UnifiedDiagnosticEnvelope diag = ex.primaryDiagnostic();
        assertCompactEnvelopeInvariants(diag);
        assertEquals(expectedStage, diag.stage());
        assertEquals(expectedCode, diag.code());
        assertTrue(diag.origin().startsWith(expectedOriginPrefix.split("#")[0]),
                "Unexpected origin: " + diag.origin());
    }

    @Test
    void enforcesLinearTransactionConsumptionOnce() {
        String unconsumedTx = """
                module unconsumed_tx

                artifact Tx.Leak [Db] -> int {
                  on call()
                  tx = Db.txBegin()
                    | DbIo(msg) -> 0
                  emit 1
                }
                """;
        RosettaCompileException leakEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("unconsumed_tx.ros", unconsumedTx)
        );
        UnifiedDiagnosticEnvelope leakDiag = leakEx.primaryDiagnostic();
        assertCompactEnvelopeInvariants(leakDiag);
        assertEquals("EFFECT", leakDiag.stage());
        assertEquals("LINEARITY_VIOLATION", leakDiag.code());
        assertEquals("Tx.Leak#tx", leakDiag.origin());

        String doubleCommitTx = """
                module double_commit_tx

                artifact Tx.DoubleCommit [Db] -> bool {
                  on call()
                  tx = Db.txBegin()
                    | DbIo(msg) -> false
                  c1 = Db.txCommit(tx)
                    | DbIo(msg) -> false
                  c2 = Db.txCommit(tx)
                    | DbIo(msg) -> false
                  emit c2
                }
                """;
        RosettaCompileException dblEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("double_commit_tx.ros", doubleCommitTx)
        );
        assertEquals("LINEARITY_VIOLATION", dblEx.primaryDiagnostic().code());
    }

    @Test
    void rejectsSyntaxErrorsForbiddenPipeOperatorsAndNonExhaustiveMatch() {
        String forbiddenPipe = """
                module bad_pipe
                artifact A.Run [] -> int {
                  on call(x: int)
                  y = x |> f
                  emit y
                }
                """;
        RosettaCompileException lexEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("bad_pipe.ros", forbiddenPipe)
        );
        assertCompactEnvelopeInvariants(lexEx.primaryDiagnostic());
        assertEquals("PARSE", lexEx.primaryDiagnostic().stage());
        assertEquals("CONTRACT", lexEx.primaryDiagnostic().code());

        String nonExhaustiveEnumMatch = """
                module bad_match
                schema State = enum[OPEN, CLOSED, PENDING]
                artifact A.Check [] -> int {
                  on call(s: State)
                  code = match s { | OPEN -> 1 | CLOSED -> 2 }
                  emit code
                }
                """;
        RosettaCompileException matchEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("bad_match.ros", nonExhaustiveEnumMatch)
        );
        assertCompactEnvelopeInvariants(matchEx.primaryDiagnostic());
        assertEquals("EFFECT", matchEx.primaryDiagnostic().stage());
        assertEquals("UNHANDLED_ERROR_VARIANT", matchEx.primaryDiagnostic().code());

        String typeMismatch = """
                module bad_type
                artifact A.TypeErr [] -> int {
                  on call()
                  emit "not_an_int"
                }
                """;
        RosettaCompileException typeEx = assertThrows(
                RosettaCompileException.class,
                () -> compiler.check("bad_type.ros", typeMismatch)
        );
        assertCompactEnvelopeInvariants(typeEx.primaryDiagnostic());
        assertEquals("TYPE", typeEx.primaryDiagnostic().stage());
        assertEquals("CONTRACT", typeEx.primaryDiagnostic().code());
    }

    private static void assertCompactEnvelopeInvariants(UnifiedDiagnosticEnvelope diag) {
        assertNotNull(diag);
        String json = diag.toJsonLine();
        assertFalse(json.contains("\n"), "Diagnostic envelope must be single-line JSON");
        int byteLen = json.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(byteLen >= 60 && byteLen <= 350,
                "Envelope size out of [60..350] byte budget (" + byteLen + "): " + json);
        UnifiedDiagnosticEnvelope roundTripped = UnifiedDiagnosticEnvelope.fromJson(json);
        assertEquals(diag.stage(), roundTripped.stage());
        assertEquals(diag.code(), roundTripped.code());
        assertEquals(diag.origin(), roundTripped.origin());
    }
}
