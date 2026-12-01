package dev.rosetta.compiler.patch;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.compiler.ast.DeclAst.AnnotationAst;
import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.FieldDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.SchemaDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyStmtAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.ast.SourceSpan;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hash.MerkleHasher;
import dev.rosetta.compiler.syntax.CanonicalFormatter;
import dev.rosetta.compiler.syntax.RosettaParser;
import dev.rosetta.runtime.core.StrictJsonCodec;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Node-addressed NDJSON AST patch engine implementing Rosetta's atomic mutation operations:
 * {@code add_schema_field}, {@code update_schema_field}, {@code remove_schema_field},
 * {@code upsert_schema}, {@code upsert_policy}, {@code use_policy}, {@code add_oracle},
 * {@code add_node}, {@code replace_node}, {@code set_guard}, {@code wire_error},
 * {@code delete_node}, {@code update_artifact_caps}, {@code replace_emit}, and {@code update_topology}.
 */
public final class NodePatchEngine {

    public record PatchResult(
            ModuleAst module,
            String canonicalSource,
            MerkleHasher.ModuleMerkleDigest digest,
            int appliedOps
    ) {
    }

    private NodePatchEngine() {
    }

    public static PatchResult applyNdjson(String baseSource, String ndjsonPatches) {
        ModuleAst base = RosettaParser.parse("patch_base", baseSource);
        return applyNdjson(base, ndjsonPatches);
    }

    public static PatchResult applyNdjson(ModuleAst baseModule, String ndjsonPatches) {
        Objects.requireNonNull(baseModule, "baseModule");
        ModuleAst cur = baseModule;
        int count = 0;
        if (ndjsonPatches != null && !ndjsonPatches.isBlank()) {
            String[] lines = ndjsonPatches.replace("\r\n", "\n").split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty() || line.startsWith("//") || line.startsWith("#")) {
                    continue;
                }
                final JsonNode patchNode;
                try {
                    patchNode = StrictJsonCodec.readTree(line);
                } catch (IllegalArgumentException ex) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.parseError(cur.name(), i + 1, 1, "json_patch_object", line)
                    );
                }
                cur = applySingleOp(cur, patchNode, i + 1);
                count++;
            }
        }
        String formatted = CanonicalFormatter.format(cur);
        MerkleHasher.ModuleMerkleDigest digest = MerkleHasher.hashModule(cur);
        return new PatchResult(cur, formatted, digest, count);
    }

    private static ModuleAst applySingleOp(ModuleAst mod, JsonNode json, int lineNo) {
        String op = reqText(mod.name(), json, "op", lineNo);
        return switch (op) {
            case "add_schema_field" -> addSchemaField(mod, json, lineNo);
            case "update_schema_field" -> updateSchemaField(mod, json, lineNo);
            case "remove_schema_field" -> removeSchemaField(mod, json, lineNo);
            case "upsert_schema" -> upsertSchema(mod, json, lineNo);
            case "upsert_policy" -> upsertPolicy(mod, json, lineNo);
            case "use_policy" -> usePolicy(mod, json, lineNo);
            case "add_oracle" -> addOracle(mod, json, lineNo);
            case "add_node" -> addNode(mod, json, lineNo);
            case "replace_node" -> replaceNode(mod, json, lineNo);
            case "set_guard" -> setGuard(mod, json, lineNo);
            case "wire_error" -> wireError(mod, json, lineNo);
            case "delete_node" -> deleteNode(mod, json, lineNo);
            case "update_artifact_caps" -> updateArtifactCaps(mod, json, lineNo);
            case "replace_emit" -> replaceEmit(mod, json, lineNo);
            case "update_topology" -> updateTopology(mod, json, lineNo);
            default -> throw patchError(mod.name() + "#patchL" + lineNo, "known_patch_op", op, "Unsupported patch op");
        };
    }

    private static ModuleAst upsertPolicy(ModuleAst mod, JsonNode json, int lineNo) {
        String policyName = reqText(mod.name(), json, "policy", lineNo);
        List<AnnotationAst> anns = parseOptionalAnnotations(json);

        List<ParamDeclAst> params = new ArrayList<>();
        JsonNode paramsNode = json.get("params");
        if (paramsNode != null && !paramsNode.isNull()) {
            if (!paramsNode.isArray()) {
                throw patchError(mod.name() + "#patchL" + lineNo, "params_array", paramsNode.getNodeType().name(),
                        "Policy 'params' must be a JSON array");
            }
            for (JsonNode pItem : paramsNode) {
                String pName = reqText(mod.name(), pItem, "name", lineNo);
                TypeSpecAst pType = RosettaParser.parseTypeSpecFragment(reqText(mod.name(), pItem, "type", lineNo));
                List<AnnotationAst> pAnns = parseOptionalAnnotations(pItem);
                params.add(new ParamDeclAst(pAnns, pName, pType));
            }
        }

        JsonNode armsNode = json.get("arms");
        if (armsNode == null || !armsNode.isArray() || armsNode.isEmpty()) {
            throw patchError(mod.name() + "#patchL" + lineNo, "non_empty_arms_array", "missing",
                    "Policy 'arms' must be a non-empty JSON array");
        }
        List<ErrorArmAst> arms = new ArrayList<>(armsNode.size());
        for (JsonNode aItem : armsNode) {
            PatternAst pat = RosettaParser.parsePatternFragment(reqText(mod.name(), aItem, "pattern", lineNo));
            if (!(pat instanceof PatternAst.VariantPat)) {
                throw patchError(policyName, "variant_pattern_no_wildcard", String.valueOf(pat),
                        "Policy arm must match an explicit error variant without wildcard");
            }
            ExprAst handler = RosettaParser.parseExprFragment(reqText(mod.name(), aItem, "handler", lineNo));
            arms.add(new ErrorArmAst(pat, handler, SourceSpan.SYNTHETIC));
        }

        PolicyDeclAst nextDecl = new PolicyDeclAst(anns, policyName, params, arms, SourceSpan.SYNTHETIC);
        List<PolicyDeclAst> updated = new ArrayList<>(mod.policies().size() + 1);
        boolean replaced = false;
        for (PolicyDeclAst existing : mod.policies()) {
            if (existing.name().equals(policyName)) {
                updated.add(nextDecl);
                replaced = true;
            } else {
                updated.add(existing);
            }
        }
        if (!replaced) {
            updated.add(nextDecl);
        }
        return new ModuleAst(mod.name(), mod.schemas(), mod.ports(), updated, mod.artifacts(), mod.topologies());
    }

    private static ModuleAst usePolicy(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        List<PolicyRefAst> refs = parsePolicyRefsArray(mod.name(), json, "policies", lineNo, true);
        return rewriteArtifact(mod, artName, art -> new ArtifactDeclAst(
                art.annotations(),
                art.qualifiedName(),
                art.capabilities(),
                art.returnType(),
                art.trigger(),
                refs,
                art.oracles(),
                art.nodes(),
                art.emitExpr(),
                art.span()
        ));
    }

    private static ModuleAst addOracle(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        String kind = reqText(mod.name(), json, "kind", lineNo);
        if (!"req".equals(kind) && !"ens".equals(kind) && !"inv".equals(kind)) {
            throw patchError(artName, "req|ens|inv", kind, "Invalid oracle kind");
        }
        ExprAst expr = RosettaParser.parseExprFragment(reqText(mod.name(), json, "expr", lineNo));
        return rewriteArtifact(mod, artName, art -> {
            List<dev.rosetta.compiler.ast.DeclAst.OracleAst> nextOracles = new ArrayList<>(art.oracles());
            nextOracles.add(new dev.rosetta.compiler.ast.DeclAst.OracleAst(kind, expr, SourceSpan.SYNTHETIC));
            return new ArtifactDeclAst(
                    art.annotations(),
                    art.qualifiedName(),
                    art.capabilities(),
                    art.returnType(),
                    art.trigger(),
                    art.usedPolicies(),
                    nextOracles,
                    art.nodes(),
                    art.emitExpr(),
                    art.span()
            );
        });
    }

    private static ModuleAst upsertSchema(ModuleAst mod, JsonNode json, int lineNo) {
        String schemaName = reqText(mod.name(), json, "schema", lineNo);
        String beforeSchema = optText(json, "before");
        String afterSchema = optText(json, "after");
        if (beforeSchema != null && afterSchema != null) {
            throw patchError(mod.name() + "#patchL" + lineNo, "single_anchor", "before+after",
                    "Cannot specify both 'before' and 'after' anchors");
        }

        boolean isBlock = json.has("fields") && !json.get("fields").isNull();
        TypeSpecAst aliasType = null;
        List<FieldDeclAst> blockFields = List.of();
        if (isBlock) {
            JsonNode fieldsNode = json.get("fields");
            if (!fieldsNode.isArray()) {
                throw patchError(mod.name() + "#patchL" + lineNo, "fields_array", fieldsNode.getNodeType().name(),
                        "Schema 'fields' must be a JSON array");
            }
            List<FieldDeclAst> parsedFields = new ArrayList<>(fieldsNode.size());
            Set<String> seenNames = new LinkedHashSet<>();
            for (JsonNode item : fieldsNode) {
                if (item == null || !item.isObject()) {
                    throw patchError(mod.name() + "#patchL" + lineNo, "field_object", String.valueOf(item),
                            "Schema field entry must be a JSON object");
                }
                String fname = reqText(mod.name(), item, "name", lineNo);
                if (!seenNames.add(fname)) {
                    throw patchError(schemaName + "#" + fname, "unique_field", fname, "Duplicate field");
                }
                TypeSpecAst ftype = RosettaParser.parseTypeSpecFragment(reqText(mod.name(), item, "type", lineNo));
                String fdefRaw = optText(item, "default");
                LiteralAst fdef = fdefRaw != null ? RosettaParser.parseLiteralFragment(fdefRaw) : null;
                List<AnnotationAst> fanns = parseOptionalAnnotations(item);
                parsedFields.add(new FieldDeclAst(fanns, fname, ftype, fdef, SourceSpan.SYNTHETIC));
            }
            blockFields = parsedFields;
        } else {
            aliasType = RosettaParser.parseTypeSpecFragment(reqText(mod.name(), json, "type", lineNo));
        }

        boolean hasExplicitAnns = json.has("annotations") && !json.get("annotations").isNull();
        List<AnnotationAst> explicitAnns = hasExplicitAnns ? parseOptionalAnnotations(json) : List.of();

        List<SchemaDeclAst> updated = new ArrayList<>(mod.schemas().size() + 1);
        boolean replaced = false;
        for (SchemaDeclAst s : mod.schemas()) {
            if (s.name().equals(schemaName)) {
                List<AnnotationAst> nextAnns = hasExplicitAnns ? explicitAnns : s.annotations();
                updated.add(new SchemaDeclAst(nextAnns, schemaName, !isBlock, aliasType, blockFields, s.span()));
                replaced = true;
            } else {
                updated.add(s);
            }
        }

        if (!replaced) {
            SchemaDeclAst newSchema = new SchemaDeclAst(
                    explicitAnns, schemaName, !isBlock, aliasType, blockFields, SourceSpan.SYNTHETIC);
            List<SchemaDeclAst> insertedList = new ArrayList<>(mod.schemas().size() + 1);
            boolean inserted = false;
            for (SchemaDeclAst s : mod.schemas()) {
                if (!inserted && beforeSchema != null && s.name().equals(beforeSchema)) {
                    insertedList.add(newSchema);
                    inserted = true;
                }
                insertedList.add(s);
                if (!inserted && afterSchema != null && s.name().equals(afterSchema)) {
                    insertedList.add(newSchema);
                    inserted = true;
                }
            }
            if (!inserted) {
                if (beforeSchema != null || afterSchema != null) {
                    throw patchError(mod.name(), beforeSchema != null ? beforeSchema : afterSchema, "missing",
                            "Anchor schema not found");
                }
                insertedList.add(newSchema);
            }
            updated = insertedList;
        }
        return new ModuleAst(mod.name(), updated, mod.ports(), mod.policies(), mod.artifacts(), mod.topologies());
    }

    private static ModuleAst addSchemaField(ModuleAst mod, JsonNode json, int lineNo) {
        String schemaName = reqText(mod.name(), json, "schema", lineNo);
        String fieldName = reqText(mod.name(), json, "field", lineNo);
        TypeSpecAst type = RosettaParser.parseTypeSpecFragment(reqText(mod.name(), json, "type", lineNo));
        LiteralAst def = optText(json, "default") != null
                ? RosettaParser.parseLiteralFragment(optText(json, "default"))
                : null;
        List<AnnotationAst> anns = parseOptionalAnnotations(json);

        List<SchemaDeclAst> updated = new ArrayList<>(mod.schemas().size());
        boolean found = false;
        for (SchemaDeclAst s : mod.schemas()) {
            if (s.name().equals(schemaName)) {
                if (s.aliasForm()) {
                    throw patchError(schemaName, "block_schema", "alias_schema", "Cannot add field to alias schema");
                }
                for (FieldDeclAst existing : s.blockFields()) {
                    if (existing.name().equals(fieldName)) {
                        throw patchError(schemaName + "#" + fieldName, "unique_field", fieldName, "Duplicate field");
                    }
                }
                List<FieldDeclAst> nextFields = new ArrayList<>(s.blockFields());
                nextFields.add(new FieldDeclAst(anns, fieldName, type, def, SourceSpan.SYNTHETIC));
                updated.add(new SchemaDeclAst(s.annotations(), s.name(), false, null, nextFields, s.span()));
                found = true;
            } else {
                updated.add(s);
            }
        }
        if (!found) {
            throw patchError(mod.name(), schemaName, "missing", "Schema not found");
        }
        return new ModuleAst(mod.name(), updated, mod.ports(), mod.policies(), mod.artifacts(), mod.topologies());
    }

    private static ModuleAst updateSchemaField(ModuleAst mod, JsonNode json, int lineNo) {
        String schemaName = reqText(mod.name(), json, "schema", lineNo);
        String fieldName = reqText(mod.name(), json, "field", lineNo);
        String newTypeRaw = optText(json, "type");
        boolean hasDefaultKey = json.has("default");
        String newDefRaw = optText(json, "default");

        List<SchemaDeclAst> updated = new ArrayList<>(mod.schemas().size());
        boolean fieldUpdated = false;
        for (SchemaDeclAst s : mod.schemas()) {
            if (s.name().equals(schemaName)) {
                List<FieldDeclAst> nextFields = new ArrayList<>(s.blockFields().size());
                for (FieldDeclAst f : s.blockFields()) {
                    if (f.name().equals(fieldName)) {
                        TypeSpecAst nextType = newTypeRaw != null
                                ? RosettaParser.parseTypeSpecFragment(newTypeRaw)
                                : f.type();
                        LiteralAst nextDef = hasDefaultKey
                                ? (newDefRaw == null ? null : RosettaParser.parseLiteralFragment(newDefRaw))
                                : f.defaultValue();
                        List<AnnotationAst> nextAnns = json.has("annotations")
                                ? parseOptionalAnnotations(json)
                                : f.annotations();
                        nextFields.add(new FieldDeclAst(nextAnns, f.name(), nextType, nextDef, f.span()));
                        fieldUpdated = true;
                    } else {
                        nextFields.add(f);
                    }
                }
                updated.add(new SchemaDeclAst(s.annotations(), s.name(), s.aliasForm(), s.aliasType(), nextFields, s.span()));
            } else {
                updated.add(s);
            }
        }
        if (!fieldUpdated) {
            throw patchError(schemaName, fieldName, "missing", "Schema field not found");
        }
        return new ModuleAst(mod.name(), updated, mod.ports(), mod.policies(), mod.artifacts(), mod.topologies());
    }

    private static ModuleAst removeSchemaField(ModuleAst mod, JsonNode json, int lineNo) {
        String schemaName = reqText(mod.name(), json, "schema", lineNo);
        String fieldName = reqText(mod.name(), json, "field", lineNo);
        List<SchemaDeclAst> updated = new ArrayList<>(mod.schemas().size());
        boolean removed = false;
        for (SchemaDeclAst s : mod.schemas()) {
            if (s.name().equals(schemaName)) {
                List<FieldDeclAst> nextFields = new ArrayList<>(s.blockFields().size());
                for (FieldDeclAst f : s.blockFields()) {
                    if (f.name().equals(fieldName)) {
                        removed = true;
                    } else {
                        nextFields.add(f);
                    }
                }
                updated.add(new SchemaDeclAst(s.annotations(), s.name(), s.aliasForm(), s.aliasType(), nextFields, s.span()));
            } else {
                updated.add(s);
            }
        }
        if (!removed) {
            throw patchError(schemaName, fieldName, "missing", "Schema field not found");
        }
        return new ModuleAst(mod.name(), updated, mod.ports(), mod.policies(), mod.artifacts(), mod.topologies());
    }

    private static ModuleAst addNode(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        String nodeId = reqText(mod.name(), json, "node", lineNo);
        ExprAst expr = RosettaParser.parseExprFragment(reqText(mod.name(), json, "expr", lineNo));
        String afterNode = optText(json, "after");
        String beforeNode = optText(json, "before");
        List<PolicyRefAst> polRefs = parsePolicyRefsArray(mod.name(), json, "policies", lineNo, false);
        NodeDeclAst newNode = new NodeDeclAst(nodeId, new NodeRhsAst.ExprRhs(expr), List.of(), polRefs, SourceSpan.SYNTHETIC);

        return rewriteArtifact(mod, artName, art -> {
            for (NodeDeclAst existing : art.nodes()) {
                if (existing.id().equals(nodeId)) {
                    throw patchError(artName + "#" + nodeId, "unique_node_id", nodeId, "Duplicate SSA node");
                }
            }
            List<NodeDeclAst> nextNodes = new ArrayList<>(art.nodes().size() + 1);
            boolean inserted = false;
            for (NodeDeclAst n : art.nodes()) {
                if (beforeNode != null && n.id().equals(beforeNode)) {
                    nextNodes.add(newNode);
                    inserted = true;
                }
                nextNodes.add(n);
                if (afterNode != null && n.id().equals(afterNode)) {
                    nextNodes.add(newNode);
                    inserted = true;
                }
            }
            if (!inserted) {
                if (afterNode != null || beforeNode != null) {
                    throw patchError(artName, afterNode != null ? afterNode : beforeNode, "missing", "Anchor node not found");
                }
                nextNodes.add(newNode);
            }
            return copyArtifactWithNodes(art, nextNodes);
        });
    }

    private static ModuleAst replaceNode(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        String nodeId = reqText(mod.name(), json, "node", lineNo);
        ExprAst expr = RosettaParser.parseExprFragment(reqText(mod.name(), json, "expr", lineNo));
        boolean hasPolicies = json.has("policies") && !json.get("policies").isNull();
        List<PolicyRefAst> explicitPols = hasPolicies
                ? parsePolicyRefsArray(mod.name(), json, "policies", lineNo, false)
                : List.of();
        boolean clearArms = json.has("arms") && json.get("arms").isArray() && json.get("arms").isEmpty();

        return rewriteArtifact(mod, artName, art -> {
            List<NodeDeclAst> nextNodes = new ArrayList<>(art.nodes().size());
            boolean replaced = false;
            for (NodeDeclAst n : art.nodes()) {
                if (n.id().equals(nodeId)) {
                    List<PolicyRefAst> pols = hasPolicies ? explicitPols : n.policyRefs();
                    List<ErrorArmAst> arms = clearArms ? List.of() : n.errorArms();
                    nextNodes.add(new NodeDeclAst(n.id(), new NodeRhsAst.ExprRhs(expr), arms, pols, n.span()));
                    replaced = true;
                } else {
                    nextNodes.add(n);
                }
            }
            if (!replaced) {
                throw patchError(artName, nodeId, "missing", "Target node not found");
            }
            return copyArtifactWithNodes(art, nextNodes);
        });
    }

    private static ModuleAst setGuard(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        String nodeId = reqText(mod.name(), json, "node", lineNo);
        ExprAst cond = RosettaParser.parseExprFragment(reqText(mod.name(), json, "condition", lineNo));
        String elseErr = reqText(mod.name(), json, "elseError", lineNo);
        String handlerRaw = optText(json, "handler");
        List<PolicyRefAst> polRefs = parsePolicyRefsArray(mod.name(), json, "policies", lineNo, false);
        String afterNode = optText(json, "after");

        List<ErrorArmAst> arms = List.of();
        if (handlerRaw != null && !handlerRaw.isBlank()) {
            ExprAst handler = RosettaParser.parseExprFragment(handlerRaw);
            arms = List.of(new ErrorArmAst(
                    new PatternAst.VariantPat(elseErr, false, List.of()),
                    handler,
                    SourceSpan.SYNTHETIC
            ));
        }

        NodeDeclAst guardNode = new NodeDeclAst(
                nodeId,
                new NodeRhsAst.GuardRhs(cond, elseErr),
                arms,
                polRefs,
                SourceSpan.SYNTHETIC
        );

        return rewriteArtifact(mod, artName, art -> {
            List<NodeDeclAst> nextNodes = new ArrayList<>(art.nodes().size() + 1);
            boolean updated = false;
            for (NodeDeclAst n : art.nodes()) {
                if (n.id().equals(nodeId)) {
                    nextNodes.add(guardNode);
                    updated = true;
                } else {
                    nextNodes.add(n);
                    if (!updated && afterNode != null && n.id().equals(afterNode)) {
                        nextNodes.add(guardNode);
                        updated = true;
                    }
                }
            }
            if (!updated) {
                throw patchError(artName, nodeId, "missing", "Guard target node not found");
            }
            return copyArtifactWithNodes(art, nextNodes);
        });
    }

    private static ModuleAst wireError(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        String nodeId = reqText(mod.name(), json, "node", lineNo);
        String policyRaw = optText(json, "policy");

        if (policyRaw != null && !policyRaw.isBlank()) {
            PolicyRefAst pref = RosettaParser.parsePolicyRefFragment(policyRaw);
            return rewriteArtifact(mod, artName, art -> {
                List<NodeDeclAst> nextNodes = new ArrayList<>(art.nodes().size());
                boolean foundNode = false;
                for (NodeDeclAst n : art.nodes()) {
                    if (n.id().equals(nodeId)) {
                        foundNode = true;
                        List<PolicyRefAst> nextPols = new ArrayList<>(n.policyRefs().size() + 1);
                        boolean replacedPol = false;
                        for (PolicyRefAst existing : n.policyRefs()) {
                            if (existing.policyName().equals(pref.policyName())) {
                                nextPols.add(pref);
                                replacedPol = true;
                            } else {
                                nextPols.add(existing);
                            }
                        }
                        if (!replacedPol) {
                            nextPols.add(pref);
                        }
                        nextNodes.add(new NodeDeclAst(n.id(), n.rhs(), n.errorArms(), nextPols, n.span()));
                    } else {
                        nextNodes.add(n);
                    }
                }
                if (!foundNode) {
                    throw patchError(artName, nodeId, "missing", "Node not found for wire_error");
                }
                return copyArtifactWithNodes(art, nextNodes);
            });
        }

        PatternAst pat = RosettaParser.parsePatternFragment(reqText(mod.name(), json, "pattern", lineNo));
        ExprAst handler = RosettaParser.parseExprFragment(reqText(mod.name(), json, "handler", lineNo));
        ErrorArmAst newArm = new ErrorArmAst(pat, handler, SourceSpan.SYNTHETIC);

        return rewriteArtifact(mod, artName, art -> {
            List<NodeDeclAst> nextNodes = new ArrayList<>(art.nodes().size());
            boolean foundNode = false;
            for (NodeDeclAst n : art.nodes()) {
                if (n.id().equals(nodeId)) {
                    foundNode = true;
                    List<ErrorArmAst> nextArms = new ArrayList<>(n.errorArms().size() + 1);
                    boolean replacedArm = false;
                    for (ErrorArmAst existing : n.errorArms()) {
                        if (samePatternHead(existing.pattern(), pat)) {
                            nextArms.add(newArm);
                            replacedArm = true;
                        } else {
                            nextArms.add(existing);
                        }
                    }
                    if (!replacedArm) {
                        nextArms.add(newArm);
                    }
                    nextNodes.add(new NodeDeclAst(n.id(), n.rhs(), nextArms, n.policyRefs(), n.span()));
                } else {
                    nextNodes.add(n);
                }
            }
            if (!foundNode) {
                throw patchError(artName, nodeId, "missing", "Node not found for wire_error");
            }
            return copyArtifactWithNodes(art, nextNodes);
        });
    }

    private static ModuleAst deleteNode(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        String nodeId = reqText(mod.name(), json, "node", lineNo);

        return rewriteArtifact(mod, artName, art -> {
            List<NodeDeclAst> nextNodes = new ArrayList<>(art.nodes().size());
            boolean deleted = false;
            for (NodeDeclAst n : art.nodes()) {
                if (n.id().equals(nodeId)) {
                    deleted = true;
                } else {
                    nextNodes.add(n);
                }
            }
            if (!deleted) {
                throw patchError(artName, nodeId, "missing", "Node not found for delete_node");
            }
            return copyArtifactWithNodes(art, nextNodes);
        });
    }

    private static ModuleAst updateArtifactCaps(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        List<String> toAdd = readOptionalStringArray(mod.name(), json, "add", lineNo);
        List<String> toRemove = readOptionalStringArray(mod.name(), json, "remove", lineNo);

        return rewriteArtifact(mod, artName, art -> {
            Set<String> caps = new LinkedHashSet<>(art.capabilities());
            caps.removeAll(toRemove);
            caps.addAll(toAdd);
            return new ArtifactDeclAst(
                    art.annotations(),
                    art.qualifiedName(),
                    List.copyOf(caps),
                    art.returnType(),
                    art.trigger(),
                    art.usedPolicies(),
                    art.oracles(),
                    art.nodes(),
                    art.emitExpr(),
                    art.span()
            );
        });
    }

    private static ModuleAst replaceEmit(ModuleAst mod, JsonNode json, int lineNo) {
        String artName = reqText(mod.name(), json, "artifact", lineNo);
        ExprAst newEmit = RosettaParser.parseExprFragment(reqText(mod.name(), json, "expr", lineNo));
        return rewriteArtifact(mod, artName, art -> new ArtifactDeclAst(
                art.annotations(),
                art.qualifiedName(),
                art.capabilities(),
                art.returnType(),
                art.trigger(),
                art.usedPolicies(),
                art.oracles(),
                art.nodes(),
                newEmit,
                art.span()
        ));
    }

    private static ModuleAst updateTopology(ModuleAst mod, JsonNode json, int lineNo) {
        String topoName = reqText(mod.name(), json, "topology", lineNo);
        String portName = reqText(mod.name(), json, "port", lineNo);
        ExprAst provider = RosettaParser.parseExprFragment(reqText(mod.name(), json, "provider", lineNo));

        List<TopologyDeclAst> nextTopos = new ArrayList<>(mod.topologies().size());
        boolean foundTopo = false;
        for (TopologyDeclAst topo : mod.topologies()) {
            if (topo.name().equals(topoName)) {
                foundTopo = true;
                List<TopologyStmtAst> nextStmts = new ArrayList<>(topo.statements().size() + 1);
                boolean replacedBind = false;
                for (TopologyStmtAst stmt : topo.statements()) {
                    if (stmt instanceof TopologyStmtAst.BindStmt b && b.portName().equals(portName)) {
                        nextStmts.add(new TopologyStmtAst.BindStmt(portName, provider));
                        replacedBind = true;
                    } else {
                        nextStmts.add(stmt);
                    }
                }
                if (!replacedBind) {
                    nextStmts.add(new TopologyStmtAst.BindStmt(portName, provider));
                }
                nextTopos.add(new TopologyDeclAst(topo.name(), nextStmts, topo.span()));
            } else {
                nextTopos.add(topo);
            }
        }
        if (!foundTopo) {
            throw patchError(mod.name(), topoName, "missing", "Topology not found");
        }
        return new ModuleAst(mod.name(), mod.schemas(), mod.ports(), mod.policies(), mod.artifacts(), nextTopos);
    }

    @FunctionalInterface
    private interface ArtifactRewriter {
        ArtifactDeclAst rewrite(ArtifactDeclAst art);
    }

    private static ModuleAst rewriteArtifact(ModuleAst mod, String artName, ArtifactRewriter rewriter) {
        List<ArtifactDeclAst> nextArts = new ArrayList<>(mod.artifacts().size());
        boolean found = false;
        for (ArtifactDeclAst art : mod.artifacts()) {
            if (art.qualifiedName().equals(artName)) {
                nextArts.add(rewriter.rewrite(art));
                found = true;
            } else {
                nextArts.add(art);
            }
        }
        if (!found) {
            throw patchError(mod.name(), artName, "missing", "Artifact not found");
        }
        return new ModuleAst(mod.name(), mod.schemas(), mod.ports(), mod.policies(), nextArts, mod.topologies());
    }

    private static ArtifactDeclAst copyArtifactWithNodes(ArtifactDeclAst art, List<NodeDeclAst> nodes) {
        return new ArtifactDeclAst(
                art.annotations(),
                art.qualifiedName(),
                art.capabilities(),
                art.returnType(),
                art.trigger(),
                art.usedPolicies(),
                art.oracles(),
                nodes,
                art.emitExpr(),
                art.span()
        );
    }

    private static boolean samePatternHead(PatternAst a, PatternAst b) {
        if (a instanceof PatternAst.VariantPat va && b instanceof PatternAst.VariantPat vb) {
            return va.name().equals(vb.name());
        }
        return a.equals(b);
    }

    private static List<PolicyRefAst> parsePolicyRefsArray(
            String modName,
            JsonNode json,
            String key,
            int lineNo,
            boolean required
    ) {
        JsonNode arr = json.get(key);
        if (arr == null || arr.isNull()) {
            if (required) {
                throw patchError(modName + "#patchL" + lineNo, key, "missing", "Missing patch property: " + key);
            }
            return List.of();
        }
        if (!arr.isArray()) {
            throw patchError(modName + "#patchL" + lineNo, key + "_array", arr.getNodeType().name(),
                    "Expected JSON array for patch property: " + key);
        }
        List<PolicyRefAst> out = new ArrayList<>(arr.size());
        for (JsonNode item : arr) {
            if (item == null || !item.isTextual() || item.asText().isBlank()) {
                throw patchError(modName + "#patchL" + lineNo, "policy_ref", String.valueOf(item),
                        "Policy reference must be a non-blank string");
            }
            out.add(RosettaParser.parsePolicyRefFragment(item.asText()));
        }
        return out;
    }

    private static List<AnnotationAst> parseOptionalAnnotations(JsonNode json) {
        JsonNode arr = json.get("annotations");
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        List<AnnotationAst> out = new ArrayList<>(arr.size());
        for (JsonNode item : arr) {
            String raw = item.asText().trim();
            if (raw.startsWith("@")) {
                raw = raw.substring(1);
            }
            int lp = raw.indexOf('(');
            if (lp > 0 && raw.endsWith(")")) {
                String name = raw.substring(0, lp);
                String argPart = raw.substring(lp + 1, raw.length() - 1).trim();
                if (argPart.startsWith("\"") && argPart.endsWith("\"") && argPart.length() >= 2) {
                    argPart = argPart.substring(1, argPart.length() - 1);
                }
                out.add(new AnnotationAst(name, argPart, SourceSpan.SYNTHETIC));
            } else {
                out.add(new AnnotationAst(raw, null, SourceSpan.SYNTHETIC));
            }
        }
        return out;
    }

    private static List<String> readOptionalStringArray(String modName, JsonNode json, String key, int lineNo) {
        JsonNode arr = json.get(key);
        if (arr == null || arr.isNull()) {
            return List.of();
        }
        if (!arr.isArray()) {
            throw patchError(modName + "#patchL" + lineNo, key + "_array", arr.getNodeType().name(),
                    "Expected JSON array for patch property: " + key);
        }
        List<String> out = new ArrayList<>(arr.size());
        for (JsonNode item : arr) {
            if (item == null || !item.isTextual() || item.asText().isBlank()) {
                throw patchError(modName + "#patchL" + lineNo, "non_blank_cap", String.valueOf(item),
                        "Capability name must be a non-blank string in: " + key);
            }
            out.add(item.asText());
        }
        return out;
    }

    private static String reqText(String modName, JsonNode json, String key, int lineNo) {
        JsonNode n = json.get(key);
        if (n == null || n.isNull() || n.asText().isBlank()) {
            throw patchError(modName + "#patchL" + lineNo, key, "missing", "Missing patch property: " + key);
        }
        return n.asText();
    }

    private static String optText(JsonNode json, String key) {
        JsonNode n = json.get(key);
        return (n == null || n.isNull()) ? null : n.asText();
    }

    private static RosettaCompileException patchError(String origin, String expected, String actual, String reason) {
        return new RosettaCompileException(
                CompilerDiagnostics.typeError(origin, expected, actual, reason, origin)
        );
    }
}
