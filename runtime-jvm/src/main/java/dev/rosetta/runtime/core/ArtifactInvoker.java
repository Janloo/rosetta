package dev.rosetta.runtime.core;

import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.port.EvidenceVector;

/**
 * Target-1 JVM execution SPI implemented by ASM-emitted Rosetta {@code Artifact} classes.
 */
@FunctionalInterface
public interface ArtifactInvoker {

    Object invoke(EvidenceVector ports, ExecutionTraceBuffer trace, Object triggerInput);
}
