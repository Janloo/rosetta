package dev.rosetta.compiler.hash;

import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.SchemaDeclAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.syntax.CanonicalFormatter;
import dev.rosetta.runtime.port.mem.JvmSha256Port;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic content-addressed Merkle-DAG hasher producing {@code sha256:<16hex>} identities
 * per SSA node, schema, port, policy, artifact, and module, preserving bit-identical hashes for v0.1 modules.
 */
public final class MerkleHasher {

    public record ArtifactHashEntry(
            String artifactName,
            String artifactHash,
            Map<String, String> nodeHashes
    ) {
        public ArtifactHashEntry {
            Objects.requireNonNull(artifactName, "artifactName");
            Objects.requireNonNull(artifactHash, "artifactHash");
            nodeHashes = Collections.unmodifiableMap(new LinkedHashMap<>(nodeHashes));
        }
    }

    public record ModuleMerkleDigest(
            String moduleName,
            String moduleHash,
            Map<String, String> schemaHashes,
            Map<String, String> portHashes,
            Map<String, String> policyHashes,
            Map<String, ArtifactHashEntry> artifactHashes
    ) {
        public ModuleMerkleDigest {
            Objects.requireNonNull(moduleName, "moduleName");
            Objects.requireNonNull(moduleHash, "moduleHash");
            schemaHashes = Collections.unmodifiableMap(new LinkedHashMap<>(schemaHashes));
            portHashes = Collections.unmodifiableMap(new LinkedHashMap<>(portHashes));
            policyHashes = policyHashes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(policyHashes));
            artifactHashes = Collections.unmodifiableMap(new LinkedHashMap<>(artifactHashes));
        }

        public ModuleMerkleDigest(
                String moduleName,
                String moduleHash,
                Map<String, String> schemaHashes,
                Map<String, String> portHashes,
                Map<String, ArtifactHashEntry> artifactHashes
        ) {
            this(moduleName, moduleHash, schemaHashes, portHashes, Map.of(), artifactHashes);
        }

        public String artifactHash(String artifactName) {
            ArtifactHashEntry entry = artifactHashes.get(artifactName);
            return entry == null ? "sha256:0000000000000000" : entry.artifactHash();
        }

        public String toCompactStub() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("module ").append(moduleName).append(" @ ").append(moduleHash).append('\n');
            for (Map.Entry<String, String> s : schemaHashes.entrySet()) {
                sb.append("schema ").append(s.getKey()).append(" @ ").append(s.getValue()).append('\n');
            }
            for (Map.Entry<String, String> p : portHashes.entrySet()) {
                sb.append("port ").append(p.getKey()).append(" @ ").append(p.getValue()).append('\n');
            }
            for (Map.Entry<String, String> pol : policyHashes.entrySet()) {
                sb.append("policy ").append(pol.getKey()).append(" @ ").append(pol.getValue()).append('\n');
            }
            for (ArtifactHashEntry a : artifactHashes.values()) {
                sb.append("artifact ").append(a.artifactName()).append(" @ ").append(a.artifactHash())
                        .append(" nodes=").append(a.nodeHashes().size()).append('\n');
            }
            return sb.toString();
        }
    }

    private MerkleHasher() {
    }

    public static ModuleMerkleDigest hashModule(ModuleAst module) {
        Objects.requireNonNull(module, "module");

        Map<String, String> schemaHashes = new LinkedHashMap<>();
        for (SchemaDeclAst schema : module.schemas()) {
            ModuleAst single = new ModuleAst(module.name(), List.of(schema), List.of(), List.of(), List.of(), List.of());
            schemaHashes.put(schema.name(), shortSha256("schema|" + CanonicalFormatter.format(single)));
        }

        Map<String, String> portHashes = new LinkedHashMap<>();
        for (PortDeclAst port : module.ports()) {
            ModuleAst single = new ModuleAst(module.name(), List.of(), List.of(port), List.of(), List.of(), List.of());
            portHashes.put(port.name(), shortSha256("port|" + CanonicalFormatter.format(single)));
        }

        Map<String, String> policyHashes = new LinkedHashMap<>();
        for (PolicyDeclAst policy : module.policies()) {
            ModuleAst single = new ModuleAst(module.name(), List.of(), List.of(), List.of(policy), List.of(), List.of());
            policyHashes.put(policy.name(), shortSha256("policy|" + CanonicalFormatter.format(single)));
        }

        Map<String, ArtifactHashEntry> artifactHashes = new LinkedHashMap<>();
        for (ArtifactDeclAst art : module.artifacts()) {
            ArtifactHashEntry entry = hashArtifact(art, schemaHashes, portHashes, policyHashes);
            artifactHashes.put(art.qualifiedName(), entry);
        }

        StringBuilder rootMaterial = new StringBuilder("module|").append(module.name());
        schemaHashes.forEach((k, v) -> rootMaterial.append("|S:").append(k).append('=').append(v));
        portHashes.forEach((k, v) -> rootMaterial.append("|P:").append(k).append('=').append(v));
        if (!policyHashes.isEmpty()) {
            policyHashes.forEach((k, v) -> rootMaterial.append("|Y:").append(k).append('=').append(v));
        }
        artifactHashes.forEach((k, v) -> rootMaterial.append("|A:").append(k).append('=').append(v.artifactHash()));
        String moduleHash = shortSha256(rootMaterial.toString());

        return new ModuleMerkleDigest(module.name(), moduleHash, schemaHashes, portHashes, policyHashes, artifactHashes);
    }

    public static ArtifactHashEntry hashArtifact(
            ArtifactDeclAst art,
            Map<String, String> schemaHashes,
            Map<String, String> portHashes
    ) {
        return hashArtifact(art, schemaHashes, portHashes, Map.of());
    }

    public static ArtifactHashEntry hashArtifact(
            ArtifactDeclAst art,
            Map<String, String> schemaHashes,
            Map<String, String> portHashes,
            Map<String, String> policyHashes
    ) {
        Map<String, String> nodeHashes = new LinkedHashMap<>();
        StringBuilder artRollup = new StringBuilder("artifact|")
                .append(art.qualifiedName())
                .append("|caps:").append(String.join(",", art.capabilities()))
                .append("|ret:").append(CanonicalFormatter.formatTypeSpec(art.returnType()));

        for (String cap : art.capabilities()) {
            String ph = portHashes.get(cap);
            if (ph != null) {
                artRollup.append("|capHash:").append(cap).append('=').append(ph);
            }
        }
        schemaHashes.forEach((s, h) -> artRollup.append("|schema:").append(s).append('=').append(h));
        if (!art.usedPolicies().isEmpty()) {
            for (PolicyRefAst pr : art.usedPolicies()) {
                artRollup.append("|usePol:").append(CanonicalFormatter.formatPolicyRef(pr))
                        .append('=').append(policyHashes.getOrDefault(pr.policyName(), "none"));
            }
        }

        for (NodeDeclAst node : art.nodes()) {
            String nh = hashNode(node, nodeHashes, policyHashes);
            nodeHashes.put(node.id(), nh);
            artRollup.append("|N:").append(node.id()).append('=').append(nh);
        }
        artRollup.append("|emit:").append(CanonicalFormatter.formatExpr(art.emitExpr()));
        String artHash = shortSha256(artRollup.toString());
        return new ArtifactHashEntry(art.qualifiedName(), artHash, nodeHashes);
    }

    public static String hashNode(NodeDeclAst node, Map<String, String> upstreamNodeHashes) {
        return hashNode(node, upstreamNodeHashes, Map.of());
    }

    public static String hashNode(
            NodeDeclAst node,
            Map<String, String> upstreamNodeHashes,
            Map<String, String> policyHashes
    ) {
        StringBuilder sb = new StringBuilder("node|").append(node.id()).append('|');
        if (node.rhs() instanceof NodeRhsAst.GuardRhs g) {
            sb.append("guard:").append(CanonicalFormatter.formatExpr(g.condition()))
                    .append("|else:").append(g.elseError());
        } else if (node.rhs() instanceof NodeRhsAst.ExprRhs e) {
            sb.append("expr:").append(CanonicalFormatter.formatExpr(e.expr()));
        }
        for (ErrorArmAst arm : node.errorArms()) {
            sb.append("|arm:").append(arm.pattern()).append("->").append(CanonicalFormatter.formatExpr(arm.handler()));
        }
        if (!node.policyRefs().isEmpty()) {
            for (PolicyRefAst pr : node.policyRefs()) {
                sb.append("|pol:@").append(CanonicalFormatter.formatPolicyRef(pr))
                        .append('=').append(policyHashes.getOrDefault(pr.policyName(), "none"));
            }
        }
        for (Map.Entry<String, String> up : upstreamNodeHashes.entrySet()) {
            if (sb.indexOf(up.getKey()) >= 0) {
                sb.append("|dep:").append(up.getKey()).append('=').append(up.getValue());
            }
        }
        return shortSha256(sb.toString());
    }

    public static String shortSha256(String material) {
        String hex = JvmSha256Port.INSTANCE.sha256Hex(material.getBytes(StandardCharsets.UTF_8));
        return "sha256:" + hex.substring(0, 16);
    }
}
