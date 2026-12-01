package dev.rosetta.compiler.ast;

import java.util.List;
import java.util.Objects;

public record ModuleAst(
        String name,
        List<DeclAst.SchemaDeclAst> schemas,
        List<DeclAst.PortDeclAst> ports,
        List<DeclAst.PolicyDeclAst> policies,
        List<DeclAst.ArtifactDeclAst> artifacts,
        List<DeclAst.TopologyDeclAst> topologies
) {
    public ModuleAst {
        Objects.requireNonNull(name, "name");
        schemas = schemas == null ? List.of() : List.copyOf(schemas);
        ports = ports == null ? List.of() : List.copyOf(ports);
        policies = policies == null ? List.of() : List.copyOf(policies);
        artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        topologies = topologies == null ? List.of() : List.copyOf(topologies);
    }

    public ModuleAst(
            String name,
            List<DeclAst.SchemaDeclAst> schemas,
            List<DeclAst.PortDeclAst> ports,
            List<DeclAst.ArtifactDeclAst> artifacts,
            List<DeclAst.TopologyDeclAst> topologies
    ) {
        this(name, schemas, ports, List.of(), artifacts, topologies);
    }
}
