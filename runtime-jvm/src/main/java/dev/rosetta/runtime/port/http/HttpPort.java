package dev.rosetta.runtime.port.http;

import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.SchemaDescriptor;
import dev.rosetta.runtime.core.Unit;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;

import java.util.List;
import java.util.Map;

/**
 * HTTP ingress/egress capability port enforcing strict contract binding and
 * Dual-Channel Error Hygiene.
 */
public interface HttpPort {

    Outcome<HttpReq> bind(
            Object triggerInput,
            SchemaDescriptor pathSchema,
            SchemaDescriptor querySchema,
            SchemaDescriptor bodySchema
    );

    Outcome<HttpReq> bindOpt(
            Object triggerInput,
            SchemaDescriptor pathSchema,
            SchemaDescriptor querySchema,
            SchemaDescriptor bodySchema
    );

    default Outcome<Unit> parseBody(Object triggerInput) {
        return Outcome.ok(Unit.INSTANCE);
    }

    HttpOut reply(int status, Object body);

    HttpOut reply(int status, Object body, Map<String, String> headers);

    HttpOut empty(int status);

    HttpOut fail(
            int status,
            String code,
            String category,
            String message,
            List<FieldViolation> violations
    );

    HttpOut fail(
            int status,
            String code,
            String category,
            String message,
            List<FieldViolation> violations,
            UnifiedDiagnosticEnvelope internalDiag
    );

    HttpPort withRequestContext(String rawPath, ClockPort clock);
}
