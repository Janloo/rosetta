package dev.rosetta.compiler.hir;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.hash.MerkleHasher;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Desugared High-Level IR module holding resolved schemas, capability ports, typed error policies,
 * policy-expanded artifacts, unexpanded source artifacts (for policy arg validation), topologies,
 * and content-addressed Merkle hashes.
 */
public record HirModule(
        String name,
        Map<String, HirType> schemas,
        Map<String, PortSpec> ports,
        Map<String, PolicySpec> policies,
        List<ArtifactDeclAst> artifacts,
        List<ArtifactDeclAst> rawArtifacts,
        List<TopologyDeclAst> topologies,
        MerkleHasher.ModuleMerkleDigest digest
) {
    public record PortOpSpec(
            String name,
            List<String> typeParams,
            List<HirType.FieldSpec> params,
            HirType returnType,
            List<HirType.VariantSpec> requiredErrors,
            List<HirType.VariantSpec> optionalErrors
    ) {
        public PortOpSpec {
            Objects.requireNonNull(name, "name");
            typeParams = typeParams == null ? List.of() : List.copyOf(typeParams);
            params = params == null ? List.of() : List.copyOf(params);
            Objects.requireNonNull(returnType, "returnType");
            requiredErrors = requiredErrors == null ? List.of() : List.copyOf(requiredErrors);
            optionalErrors = optionalErrors == null ? List.of() : List.copyOf(optionalErrors);
        }
    }

    public record PortSpec(
            String name,
            boolean builtin,
            String foreignCoordinate,
            Map<String, List<PortOpSpec>> operationsByName
    ) {
        public PortSpec {
            Objects.requireNonNull(name, "name");
            operationsByName = Collections.unmodifiableMap(new LinkedHashMap<>(operationsByName));
        }

        public List<PortOpSpec> overloads(String opName) {
            return operationsByName.getOrDefault(opName, List.of());
        }
    }

    public record PolicySpec(
            String name,
            List<HirType.FieldSpec> params,
            List<ErrorArmAst> arms
    ) {
        public PolicySpec {
            Objects.requireNonNull(name, "name");
            params = params == null ? List.of() : List.copyOf(params);
            arms = arms == null ? List.of() : List.copyOf(arms);
        }
    }

    public HirModule {
        Objects.requireNonNull(name, "name");
        schemas = Collections.unmodifiableMap(new LinkedHashMap<>(schemas));
        ports = Collections.unmodifiableMap(new LinkedHashMap<>(ports));
        policies = policies == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(policies));
        artifacts = List.copyOf(artifacts);
        rawArtifacts = rawArtifacts == null ? artifacts : List.copyOf(rawArtifacts);
        topologies = List.copyOf(topologies);
        Objects.requireNonNull(digest, "digest");
    }

    public HirModule(
            String name,
            Map<String, HirType> schemas,
            Map<String, PortSpec> ports,
            List<ArtifactDeclAst> artifacts,
            List<TopologyDeclAst> topologies,
            MerkleHasher.ModuleMerkleDigest digest
    ) {
        this(name, schemas, ports, Map.of(), artifacts, artifacts, topologies, digest);
    }
}
