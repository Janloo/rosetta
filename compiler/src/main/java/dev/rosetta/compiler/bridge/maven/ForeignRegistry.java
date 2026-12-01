package dev.rosetta.compiler.bridge.maven;

import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Ecosystem-agnostic Polyglot Dependency Bridge SPI ({@code DEC-06}).
 * Concrete Bridge #1 is {@link MavenBridgeHarvester} ({@code "maven"});
 * future bridges ({@code "npm"}, {@code "pypi"}, {@code "wasm"}) implement the same contract.
 */
public interface ForeignRegistry {

    String ecosystem();

    PortDeclAst harvestPort(
            String portName,
            String coordinate,
            List<Path> binaryArtifacts,
            Set<String> requestedOperations
    );

    String renderStub(PortDeclAst portDecl);
}
