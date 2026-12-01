package dev.rosetta.runtime.diag;

import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.http.HttpOut;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Executes compiled {@link ArtifactInvoker} bytecode purely in memory against
 * a {@link ReplayCapsule} in {@code < 5 ms}, verifying patch fixes or detecting {@code CAPSULE_DRIFT}.
 */
public final class ReplayRunner {

    public record ReplayResult(
            Object output,
            UnifiedDiagnosticEnvelope diagnostic,
            long durationNanos
    ) {
        public double durationMillis() {
            return durationNanos / 1_000_000.0;
        }
    }

    private ReplayRunner() {
    }

    public static ReplayResult replay(
            ArtifactInvoker artifact,
            ReplayCapsule capsule,
            DagIndex dagIndex
    ) {
        return replay(artifact, capsule, dagIndex, PrivacyScrubber.defaultInstance());
    }

    public static ReplayResult replay(
            ArtifactInvoker artifact,
            ReplayCapsule capsule,
            DagIndex dagIndex,
            PrivacyScrubber scrubber
    ) {
        Objects.requireNonNull(artifact, "artifact");
        Objects.requireNonNull(capsule, "capsule");
        PrivacyScrubber effectiveScrubber = scrubber == null ? PrivacyScrubber.defaultInstance() : scrubber;

        ExecutionTraceBuffer replayTrace = new ExecutionTraceBuffer();
        RecordedPortHandler handler = new RecordedPortHandler(capsule, replayTrace);
        EvidenceVector replayPorts = handler.toEvidenceVector();
        long startNanos = System.nanoTime();

        try {
            Object output = artifact.invoke(replayPorts, replayTrace, capsule.ingress());
            long elapsed = System.nanoTime() - startNanos;

            UnifiedDiagnosticEnvelope diag = resolveDiagnostic(
                    output, capsule, replayTrace, dagIndex, effectiveScrubber);
            return new ReplayResult(output, diag, elapsed);
        } catch (RecordedPortHandler.CapsuleDriftException drift) {
            long elapsed = System.nanoTime() - startNanos;
            Map<String, Object> slice = BackwardDataflowSlicer.slice(
                    capsule.artifact(), drift.nodeId(), dagIndex, replayTrace, effectiveScrubber);
            UnifiedDiagnosticEnvelope driftDiag = new UnifiedDiagnosticEnvelope(
                    "TEST",
                    "CAPSULE_DRIFT",
                    capsule.artifact() + "#" + drift.nodeId(),
                    drift.causeDetails(),
                    slice,
                    List.of("matching_port_call_sequence", "diverged"),
                    capsule.capsuleId(),
                    List.of("re_record_capsule", capsule.artifact())
            );
            return new ReplayResult(null, driftDiag, elapsed);
        } catch (OutOfMemoryError fatal) {
            throw fatal;
        } catch (Throwable t) {
            long elapsed = System.nanoTime() - startNanos;
            String failNode = replayTrace.currentNodeId();
            Map<String, Object> slice = BackwardDataflowSlicer.slice(
                    capsule.artifact(), failNode, dagIndex, replayTrace, effectiveScrubber);
            UnifiedDiagnosticEnvelope bugDiag = new UnifiedDiagnosticEnvelope(
                    "TEST",
                    "BUG_INTERNAL",
                    capsule.artifact() + "#" + failNode,
                    Map.of("exception", t.getClass().getSimpleName()),
                    slice,
                    List.of("total_outcome", "unhandled_throwable"),
                    capsule.capsuleId(),
                    List.of("inspect_node", failNode)
            );
            return new ReplayResult(null, bugDiag, elapsed);
        }
    }

    private static UnifiedDiagnosticEnvelope resolveDiagnostic(
            Object output,
            ReplayCapsule capsule,
            ExecutionTraceBuffer replayTrace,
            DagIndex dagIndex,
            PrivacyScrubber scrubber
    ) {
        if (output instanceof HttpOut httpOut && httpOut.internalDiag() != null) {
            return httpOut.internalDiag();
        }
        Optional<ExecutionTraceBuffer.PortCallRecord> failedPort = replayTrace.lastFailedPortCall();
        boolean isFaultHttp = output instanceof HttpOut httpOut && httpOut.status() >= 500;
        boolean isErrOutcome = output instanceof Outcome.Err<?>;

        if (failedPort.isPresent() && (isFaultHttp || isErrOutcome || !(output instanceof HttpOut))) {
            ExecutionTraceBuffer.PortCallRecord failRec = failedPort.get();
            return ReplayCapsuleRecorder.buildDiagnosticFromTrace(
                    capsule.artifact(),
                    failRec.nodeId(),
                    failRec,
                    replayTrace,
                    dagIndex,
                    scrubber,
                    capsule.capsuleId()
            );
        }

        if (isFaultHttp) {
            return ReplayCapsuleRecorder.buildDiagnosticFromTrace(
                    capsule.artifact(),
                    replayTrace.currentNodeId(),
                    null,
                    replayTrace,
                    dagIndex,
                    scrubber,
                    capsule.capsuleId()
            );
        }
        return null;
    }
}
