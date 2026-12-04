package dev.rosetta.compiler.hir;

import dev.rosetta.compiler.ast.DeclAst.AnnotationAst;
import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.FieldDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortOpAst;
import dev.rosetta.compiler.ast.DeclAst.SchemaDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyStmtAst;
import dev.rosetta.compiler.ast.DeclAst.VariantDeclAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.ast.TypeSpecAst.ConstraintAst;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import dev.rosetta.compiler.hash.MerkleHasher;
import dev.rosetta.compiler.hir.HirModule.PolicySpec;
import dev.rosetta.compiler.hir.HirModule.PortOpSpec;
import dev.rosetta.compiler.hir.HirModule.PortSpec;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;
import dev.rosetta.compiler.hir.HirType.VariantSpec;
import dev.rosetta.runtime.core.Sensitivity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Lowers canonical {@link ModuleAst} into {@link HirModule}, desugaring {@code pick}/{@code omit}/{@code extend},
 * resolving built-in and foreign capability ports, expanding reusable {@code policy} clauses and {@code serve *},
 * and enforcing SSA + acyclic Dataflow DAG invariants.
 */
public final class HirLowerer {

    private final ModuleAst ast;
    private final Map<String, SchemaDeclAst> rawSchemas = new LinkedHashMap<>();
    private final Map<String, HirType> resolvedSchemas = new LinkedHashMap<>();
    private final Set<String> resolvingSchemas = new LinkedHashSet<>();

    private HirLowerer(ModuleAst ast) {
        this.ast = ast;
        for (SchemaDeclAst s : ast.schemas()) {
            if (rawSchemas.put(s.name(), s) != null) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(ast.name() + "#" + s.name(), "unique_schema", s.name(), "Duplicate schema", s.name())
                );
            }
        }
    }

    public static HirModule lower(ModuleAst ast) {
        return new HirLowerer(ast).lowerModule();
    }

    private HirModule lowerModule() {
        for (String schemaName : rawSchemas.keySet()) {
            resolveSchema(schemaName);
        }

        Map<String, PortSpec> ports = new LinkedHashMap<>(createBuiltinPorts());
        for (PortDeclAst p : ast.ports()) {
            if (ports.containsKey(p.name())) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(ast.name() + "#" + p.name(), "unique_port", p.name(), "Duplicate port", p.name())
                );
            }
            ports.put(p.name(), lowerPort(p));
        }

        Map<String, PolicySpec> policies = new LinkedHashMap<>();
        for (PolicyDeclAst pol : ast.policies()) {
            if (policies.containsKey(pol.name())) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(ast.name() + "#" + pol.name(), "unique_policy", pol.name(), "Duplicate policy", pol.name())
                );
            }
            policies.put(pol.name(), lowerPolicy(pol, ports.keySet()));
        }

        List<ArtifactDeclAst> orderedArtifacts = new ArrayList<>(ast.artifacts().size());
        List<String> allArtifactNames = new ArrayList<>(ast.artifacts().size());
        for (ArtifactDeclAst art : ast.artifacts()) {
            allArtifactNames.add(art.qualifiedName());
            ArtifactDeclAst policyExpanded = PolicyExpander.expandArtifact(art, ports, policies);
            orderedArtifacts.add(verifyAndToposortArtifact(policyExpanded));
        }

        List<TopologyDeclAst> loweredTopologies = expandTopologies(ast.topologies(), allArtifactNames);

        ModuleAst canonicalized = new ModuleAst(
                ast.name(),
                ast.schemas(),
                ast.ports(),
                ast.policies(),
                orderedArtifacts,
                loweredTopologies
        );
        MerkleHasher.ModuleMerkleDigest digest = MerkleHasher.hashModule(canonicalized);
        return new HirModule(
                ast.name(),
                resolvedSchemas,
                ports,
                policies,
                orderedArtifacts,
                ast.artifacts(),
                loweredTopologies,
                digest
        );
    }

    private PolicySpec lowerPolicy(PolicyDeclAst pol, Set<String> portNames) {
        if (pol.arms().isEmpty()) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(pol.name(), "non_empty_policy", "empty", "Policy must declare at least one error arm", pol.name())
            );
        }
        List<FieldSpec> params = new ArrayList<>(pol.params().size());
        Set<String> seenParams = new HashSet<>();
        for (ParamDeclAst p : pol.params()) {
            if (!seenParams.add(p.name())) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(pol.name() + "#" + p.name(), "unique_param", p.name(), "Duplicate policy parameter", p.name())
                );
            }
            if (portNames.contains(p.name())) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(pol.name() + "#" + p.name(), "non_port_param", p.name(), "Policy parameter cannot shadow capability port", p.name())
                );
            }
            HirType pt = resolveTypeSpec(p.type(), pol.name() + "." + p.name(), Set.of());
            params.add(new FieldSpec(p.name(), pt, null, extractSensitivity(p.annotations()), false, null));
        }

        Set<String> seenVariants = new HashSet<>();
        for (ErrorArmAst arm : pol.arms()) {
            if (!(arm.pattern() instanceof PatternAst.VariantPat vp)) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(pol.name(), "variant_pattern_no_wildcard", String.valueOf(arm.pattern()), "Wildcard or literal forbidden in policy", pol.name())
                );
            }
            if (!seenVariants.add(vp.name())) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(pol.name() + "#" + vp.name(), "unique_policy_variant", vp.name(), "Duplicate error variant in policy", pol.name())
                );
            }
        }
        return new PolicySpec(pol.name(), params, pol.arms());
    }

    private static List<TopologyDeclAst> expandTopologies(List<TopologyDeclAst> topologies, List<String> allArtifactNames) {
        List<TopologyDeclAst> out = new ArrayList<>(topologies.size());
        for (TopologyDeclAst topo : topologies) {
            boolean changed = false;
            List<TopologyStmtAst> nextStmts = new ArrayList<>(topo.statements().size());
            for (TopologyStmtAst stmt : topo.statements()) {
                if (stmt instanceof TopologyStmtAst.ServeStmt s && s.wildcard()) {
                    nextStmts.add(new TopologyStmtAst.ServeStmt(allArtifactNames, false));
                    changed = true;
                } else {
                    nextStmts.add(stmt);
                }
            }
            out.add(changed ? new TopologyDeclAst(topo.name(), nextStmts, topo.span()) : topo);
        }
        return out;
    }

    private HirType resolveSchema(String name) {
        HirType cached = resolvedSchemas.get(name);
        if (cached != null) {
            return cached;
        }
        SchemaDeclAst decl = rawSchemas.get(name);
        if (decl == null) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(ast.name() + "#" + name, "declared_schema", name, "Unknown schema", name)
            );
        }
        if (!resolvingSchemas.add(name)) {
            throw new RosettaCompileException(
                    CompilerDiagnostics.dagCycle("Schema", name, List.of(name, name), Map.of())
            );
        }
        String tableName = findAnnotationArg(decl.annotations(), "table");
        boolean linear = hasAnnotation(decl.annotations(), "linear");
        boolean open = hasAnnotation(decl.annotations(), "open");

        HirType result;
        if (decl.aliasForm()) {
            HirType base = resolveTypeSpec(decl.aliasType(), name, Set.of());
            result = switch (base) {
                case HirType.EnumType en -> new HirType.EnumType(name, en.variants());
                case HirType.UnionType un -> new HirType.UnionType(name, un.variants());
                case HirType.RecordType rec -> new HirType.RecordType(
                        name,
                        tableName != null ? tableName : rec.tableName(),
                        linear || rec.linear(),
                        open || rec.open(),
                        rec.fields()
                );
                default -> base;
            };
        } else {
            List<FieldSpec> fields = new ArrayList<>(decl.blockFields().size());
            Set<String> seen = new HashSet<>();
            for (FieldDeclAst f : decl.blockFields()) {
                if (!seen.add(f.name())) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(name + "#" + f.name(), "unique_field", f.name(), "Duplicate field", f.name())
                    );
                }
                fields.add(lowerField(f, name + "." + f.name(), Set.of()));
            }
            result = new HirType.RecordType(name, tableName, linear, open, fields);
        }

        resolvingSchemas.remove(name);
        resolvedSchemas.put(name, result);
        return result;
    }

    public HirType resolveTypeSpec(TypeSpecAst spec, String contextName, Set<String> typeVars) {
        return switch (spec) {
            case TypeSpecAst.PrimType p -> lowerPrimType(p, contextName);
            case TypeSpecAst.ContainerType c -> switch (c.kind()) {
                case "opt" -> new HirType.OptType(resolveTypeSpec(c.args().get(0), contextName, typeVars));
                case "list" -> new HirType.ListType(resolveTypeSpec(c.args().get(0), contextName, typeVars));
                case "page" -> new HirType.PageType(resolveTypeSpec(c.args().get(0), contextName, typeVars));
                case "map" -> new HirType.MapType(
                        resolveTypeSpec(c.args().get(0), contextName, typeVars),
                        resolveTypeSpec(c.args().get(1), contextName, typeVars)
                );
                default -> throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(contextName, "container_type", c.kind(), "Unknown container", contextName)
                );
            };
            case TypeSpecAst.PickType pk -> {
                HirType base = resolveSchema(pk.baseSchema());
                if (!(base instanceof HirType.RecordType rec)) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(contextName, "record_schema", pk.baseSchema(), "pick requires record schema", contextName)
                    );
                }
                List<FieldSpec> picked = new ArrayList<>(pk.fields().size());
                for (String fname : pk.fields()) {
                    FieldSpec fs = rec.field(fname);
                    if (fs == null) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(contextName, "field_in_" + pk.baseSchema(), fname, "Unknown field in pick", contextName)
                        );
                    }
                    picked.add(fs);
                }
                yield new HirType.RecordType(contextName, null, false, picked);
            }
            case TypeSpecAst.OmitType om -> {
                HirType base = resolveSchema(om.baseSchema());
                if (!(base instanceof HirType.RecordType rec)) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(contextName, "record_schema", om.baseSchema(), "omit requires record schema", contextName)
                    );
                }
                Set<String> omitted = new HashSet<>(om.fields());
                for (String fname : om.fields()) {
                    if (rec.field(fname) == null) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(contextName, "field_in_" + om.baseSchema(), fname, "Unknown field in omit", contextName)
                        );
                    }
                }
                List<FieldSpec> kept = new ArrayList<>();
                for (FieldSpec fs : rec.fields()) {
                    if (!omitted.contains(fs.name())) {
                        kept.add(fs);
                    }
                }
                yield new HirType.RecordType(contextName, null, false, kept);
            }
            case TypeSpecAst.ExtendType ex -> {
                HirType base = resolveTypeSpec(ex.baseType(), contextName + "$base", typeVars);
                if (!(base instanceof HirType.RecordType rec)) {
                    throw new RosettaCompileException(
                            CompilerDiagnostics.typeError(contextName, "record_type", base.display(), "extend requires record base", contextName)
                    );
                }
                Map<String, FieldSpec> merged = new LinkedHashMap<>(rec.fieldsByName());
                for (FieldDeclAst extra : ex.extraFields()) {
                    merged.put(extra.name(), lowerField(extra, contextName + "." + extra.name(), typeVars));
                }
                yield new HirType.RecordType(contextName, null, rec.linear(), List.copyOf(merged.values()));
            }
            case TypeSpecAst.EnumType en -> new HirType.EnumType(contextName, en.variants());
            case TypeSpecAst.UnionType un -> {
                List<VariantSpec> variants = new ArrayList<>(un.variants().size());
                for (VariantDeclAst v : un.variants()) {
                    variants.add(lowerVariant(v, contextName + "." + v.name(), typeVars));
                }
                yield new HirType.UnionType(contextName, variants);
            }
            case TypeSpecAst.InlineRecordType inl -> {
                List<FieldSpec> fields = new ArrayList<>(inl.fields().size());
                for (FieldDeclAst f : inl.fields()) {
                    fields.add(lowerField(f, contextName + "." + f.name(), typeVars));
                }
                yield new HirType.RecordType(contextName, null, false, fields);
            }
            case TypeSpecAst.RefType ref -> {
                if (typeVars.contains(ref.name())) {
                    yield new HirType.TypeVar(ref.name());
                }
                yield switch (ref.name()) {
                    case "HttpOut" -> HirType.SpecialType.HTTP_OUT;
                    case "FieldViolation" -> HirType.SpecialType.FIELD_VIOLATION;
                    case "Tx" -> HirType.SpecialType.TX;
                    default -> resolveSchema(ref.name());
                };
            }
        };
    }

    private FieldSpec lowerField(FieldDeclAst f, String ctx, Set<String> typeVars) {
        HirType resolvedType = resolveTypeSpec(f.type(), ctx, typeVars);
        Sensitivity sens = extractSensitivity(f.annotations());
        boolean pk = hasAnnotation(f.annotations(), "pk");
        boolean internal = hasAnnotation(f.annotations(), "internal");
        String uq = findAnnotationArg(f.annotations(), "unique");
        if (uq == null && hasAnnotation(f.annotations(), "unique")) {
            uq = "uq_" + f.name();
        }
        Object defVal = f.defaultValue() == null ? null : evalLiteral(f.defaultValue());
        return new FieldSpec(f.name(), resolvedType, defVal, sens, pk, uq, internal);
    }

    private VariantSpec lowerVariant(VariantDeclAst v, String ctx, Set<String> typeVars) {
        List<FieldSpec> fields = new ArrayList<>(v.fields().size());
        for (FieldDeclAst f : v.fields()) {
            fields.add(lowerField(f, ctx + "." + f.name(), typeVars));
        }
        return new VariantSpec(v.name(), fields);
    }

    public static HirType.PrimType lowerPrimTypePublic(TypeSpecAst.PrimType p, String ctx) {
        return lowerPrimTypeStatic(p, ctx);
    }

    private HirType.PrimType lowerPrimType(TypeSpecAst.PrimType p, String ctx) {
        return lowerPrimTypeStatic(p, ctx);
    }

    private static HirType.PrimType lowerPrimTypeStatic(TypeSpecAst.PrimType p, String ctx) {
        PrimKind kind = switch (p.name()) {
            case "str" -> PrimKind.STR;
            case "int" -> PrimKind.INT;
            case "dec" -> PrimKind.DEC;
            case "bool" -> PrimKind.BOOL;
            case "uuid" -> PrimKind.UUID;
            case "time" -> PrimKind.TIME;
            case "date" -> PrimKind.DATE;
            case "bytes" -> PrimKind.BYTES;
            case "unit" -> PrimKind.UNIT;
            default -> throw new RosettaCompileException(
                    CompilerDiagnostics.typeError(ctx, "primitive_type", p.name(), "Unknown primitive", ctx)
            );
        };
        if (p.constraints().isEmpty()) {
            return new HirType.PrimType(kind, RefinementSpec.NONE);
        }

        Integer minLen = null;
        Integer maxLen = null;
        String regex = null;
        Pattern compiled = null;
        BigDecimal minDec = null;
        BigDecimal exMinDec = null;
        BigDecimal maxDec = null;
        BigDecimal exMaxDec = null;
        Long minInt = null;
        Long maxInt = null;

        for (ConstraintAst c : p.constraints()) {
            switch (c) {
                case ConstraintAst.RangeConstraint rng -> {
                    if (kind == PrimKind.STR) {
                        minLen = Integer.parseInt(rng.minRaw());
                        maxLen = Integer.parseInt(rng.maxRaw());
                    } else if (kind == PrimKind.INT) {
                        minInt = Long.parseLong(rng.minRaw());
                        maxInt = Long.parseLong(rng.maxRaw());
                    } else if (kind == PrimKind.DEC) {
                        minDec = new BigDecimal(rng.minRaw());
                        maxDec = new BigDecimal(rng.maxRaw());
                    }
                }
                case ConstraintAst.CmpConstraint cmp -> {
                    if (kind == PrimKind.INT || kind == PrimKind.STR) {
                        long v = Long.parseLong(cmp.numberRaw());
                        switch (cmp.op()) {
                            case ">=" -> {
                                if (kind == PrimKind.STR) minLen = (int) v;
                                else minInt = v;
                            }
                            case ">" -> {
                                if (kind == PrimKind.STR) minLen = (int) (v + 1);
                                else minInt = v + 1;
                            }
                            case "<=" -> {
                                if (kind == PrimKind.STR) maxLen = (int) v;
                                else maxInt = v;
                            }
                            case "<" -> {
                                if (kind == PrimKind.STR) maxLen = (int) (v - 1);
                                else maxInt = v - 1;
                            }
                        }
                    } else if (kind == PrimKind.DEC) {
                        BigDecimal bd = new BigDecimal(cmp.numberRaw());
                        switch (cmp.op()) {
                            case ">=" -> minDec = bd;
                            case ">" -> exMinDec = bd;
                            case "<=" -> maxDec = bd;
                            case "<" -> exMaxDec = bd;
                        }
                    }
                }
                case ConstraintAst.RegexConstraint rx -> {
                    regex = rx.pattern();
                    try {
                        compiled = Pattern.compile(regex, Pattern.DOTALL);
                    } catch (PatternSyntaxException ex) {
                        throw new RosettaCompileException(
                                CompilerDiagnostics.typeError(ctx, "valid_regex", regex, "Invalid regex pattern", ctx)
                        );
                    }
                }
            }
        }
        return new HirType.PrimType(kind, new RefinementSpec(
                minLen, maxLen, regex, compiled, minDec, exMinDec, maxDec, exMaxDec, minInt, maxInt));
    }

    private PortSpec lowerPort(PortDeclAst p) {
        Map<String, List<PortOpSpec>> opsByName = new LinkedHashMap<>();
        for (PortOpAst op : p.ops()) {
            Set<String> tvars = new HashSet<>(op.typeParams());
            List<FieldSpec> params = new ArrayList<>(op.params().size());
            for (ParamDeclAst param : op.params()) {
                HirType pt = resolveTypeSpec(param.type(), p.name() + "." + op.name() + "." + param.name(), tvars);
                params.add(new FieldSpec(param.name(), pt, null, extractSensitivity(param.annotations()), false, null));
            }
            HirType ret = resolveTypeSpec(op.returnType(), p.name() + "." + op.name(), tvars);
            if (hasAnnotation(p.annotations(), "linear") && ret instanceof HirType.SpecialType sp) {
                ret = new HirType.SpecialType(sp.name(), true);
            }
            List<VariantSpec> errs = new ArrayList<>(op.errorVariants().size());
            for (VariantDeclAst v : op.errorVariants()) {
                errs.add(lowerVariant(v, p.name() + "." + op.name() + "." + v.name(), tvars));
            }
            opsByName.computeIfAbsent(op.name(), k -> new ArrayList<>())
                    .add(new PortOpSpec(op.name(), op.typeParams(), params, ret, errs, List.of()));
        }
        return new PortSpec(p.name(), false, p.fromCoord(), opsByName);
    }

    private ArtifactDeclAst verifyAndToposortArtifact(ArtifactDeclAst art) {
        Map<String, NodeDeclAst> nodeById = new LinkedHashMap<>();
        for (NodeDeclAst n : art.nodes()) {
            if (nodeById.put(n.id(), n) != null) {
                throw new RosettaCompileException(
                        CompilerDiagnostics.typeError(
                                art.qualifiedName() + "#" + n.id(),
                                "unique_ssa_node",
                                n.id(),
                                "Duplicate SSA node binding",
                                n.id()
                        )
                );
            }
        }

        Map<String, Set<String>> deps = new LinkedHashMap<>();
        for (NodeDeclAst n : art.nodes()) {
            Set<String> refs = new LinkedHashSet<>();
            collectNodeRefs(n, nodeById.keySet(), refs);
            deps.put(n.id(), refs);
        }

        Map<String, Integer> color = new LinkedHashMap<>();
        List<String> stack = new ArrayList<>();
        List<NodeDeclAst> sorted = new ArrayList<>(art.nodes().size());

        for (NodeDeclAst n : art.nodes()) {
            if (color.getOrDefault(n.id(), 0) == 0) {
                dfsTopo(art.qualifiedName(), n.id(), nodeById, deps, color, stack, sorted);
            }
        }

        return new ArtifactDeclAst(
                art.annotations(),
                art.qualifiedName(),
                art.capabilities(),
                art.returnType(),
                art.trigger(),
                art.usedPolicies(),
                art.oracles(),
                sorted,
                art.emitExpr(),
                art.span()
        );
    }

    private static void dfsTopo(
            String artName,
            String nodeId,
            Map<String, NodeDeclAst> nodeById,
            Map<String, Set<String>> deps,
            Map<String, Integer> color,
            List<String> stack,
            List<NodeDeclAst> sorted
    ) {
        color.put(nodeId, 1);
        stack.add(nodeId);

        for (String dep : deps.getOrDefault(nodeId, Set.of())) {
            int depState = color.getOrDefault(dep, 0);
            if (depState == 1) {
                int cycleStart = stack.indexOf(dep);
                List<String> cyclePath = new ArrayList<>(stack.subList(cycleStart, stack.size()));
                cyclePath.add(dep);
                String origin = cyclePath.get(0);
                throw new RosettaCompileException(
                        CompilerDiagnostics.dagCycle(artName, origin, cyclePath, Map.of("edge", nodeId + "->" + dep))
                );
            }
            if (depState == 0) {
                dfsTopo(artName, dep, nodeById, deps, color, stack, sorted);
            }
        }

        stack.remove(stack.size() - 1);
        color.put(nodeId, 2);
        sorted.add(nodeById.get(nodeId));
    }

    public static void collectNodeRefs(NodeDeclAst node, Set<String> candidateNodes, Set<String> out) {
        if (node.rhs() instanceof NodeRhsAst.GuardRhs g) {
            collectExprRefs(g.condition(), candidateNodes, Set.of(), out);
        } else if (node.rhs() instanceof NodeRhsAst.ExprRhs e) {
            collectExprRefs(e.expr(), candidateNodes, Set.of(), out);
        }
        for (ErrorArmAst arm : node.errorArms()) {
            Set<String> bound = extractPatternBindings(arm.pattern());
            collectExprRefs(arm.handler(), candidateNodes, bound, out);
        }
        for (PolicyRefAst pref : node.policyRefs()) {
            for (ExprAst arg : pref.args()) {
                collectExprRefs(arg, candidateNodes, Set.of(), out);
            }
        }
    }

    public static void collectExprRefs(
            ExprAst expr,
            Set<String> candidateNodes,
            Set<String> shadowedLocals,
            Set<String> out
    ) {
        switch (expr) {
            case ExprAst.LiteralExpr ignored -> {
            }
            case ExprAst.IdentExpr id -> {
                if (!shadowedLocals.contains(id.name()) && candidateNodes.contains(id.name())) {
                    out.add(id.name());
                }
            }
            case ExprAst.ParenExpr p -> collectExprRefs(p.inner(), candidateNodes, shadowedLocals, out);
            case ExprAst.RecordExpr rec -> {
                if (rec.spread() != null) {
                    collectExprRefs(rec.spread(), candidateNodes, shadowedLocals, out);
                }
                for (ExprAst.FieldAssignAst fa : rec.fields()) {
                    collectExprRefs(fa.value(), candidateNodes, shadowedLocals, out);
                }
            }
            case ExprAst.ListExpr lst -> {
                for (ExprAst el : lst.elements()) {
                    collectExprRefs(el, candidateNodes, shadowedLocals, out);
                }
            }
            case ExprAst.IfExpr iff -> {
                collectExprRefs(iff.cond(), candidateNodes, shadowedLocals, out);
                collectExprRefs(iff.thenExpr(), candidateNodes, shadowedLocals, out);
                collectExprRefs(iff.elseExpr(), candidateNodes, shadowedLocals, out);
            }
            case ExprAst.MatchExpr m -> {
                collectExprRefs(m.scrutinee(), candidateNodes, shadowedLocals, out);
                for (ExprAst.MatchArmAst arm : m.arms()) {
                    Set<String> nextShadow = new HashSet<>(shadowedLocals);
                    nextShadow.addAll(extractPatternBindings(arm.pattern()));
                    collectExprRefs(arm.body(), candidateNodes, nextShadow, out);
                }
            }
            case ExprAst.LambdaExpr lam -> {
                Set<String> nextShadow = new HashSet<>(shadowedLocals);
                for (ParamDeclAst p : lam.params()) {
                    nextShadow.add(p.name());
                }
                collectExprRefs(lam.body(), candidateNodes, nextShadow, out);
            }
            case ExprAst.UnaryExpr un -> collectExprRefs(un.operand(), candidateNodes, shadowedLocals, out);
            case ExprAst.BinaryExpr bin -> {
                collectExprRefs(bin.left(), candidateNodes, shadowedLocals, out);
                collectExprRefs(bin.right(), candidateNodes, shadowedLocals, out);
            }
            case ExprAst.FieldAccessExpr fa -> collectExprRefs(fa.target(), candidateNodes, shadowedLocals, out);
            case ExprAst.CallExpr call -> {
                collectExprRefs(call.callee(), candidateNodes, shadowedLocals, out);
                for (ExprAst arg : call.args()) {
                    collectExprRefs(arg, candidateNodes, shadowedLocals, out);
                }
            }
        }
    }

    public static Set<String> extractPatternBindings(PatternAst pat) {
        if (pat instanceof PatternAst.VariantPat vp) {
            Set<String> s = new LinkedHashSet<>();
            for (String b : vp.bindings()) {
                if (!"_".equals(b)) {
                    s.add(b);
                }
            }
            return s;
        }
        return Set.of();
    }

    public static Object evalLiteral(LiteralAst lit) {
        return switch (lit) {
            case LiteralAst.BoolLit b -> b.value();
            case LiteralAst.IntLit i -> (i.value() >= Integer.MIN_VALUE && i.value() <= Integer.MAX_VALUE)
                    ? (int) i.value()
                    : i.value();
            case LiteralAst.DecLit d -> d.value();
            case LiteralAst.StrLit s -> s.value();
        };
    }

    public static Sensitivity extractSensitivity(List<AnnotationAst> anns) {
        for (AnnotationAst a : anns) {
            switch (a.name()) {
                case "pii" -> {
                    return Sensitivity.PII;
                }
                case "sensitive" -> {
                    return Sensitivity.SENSITIVE;
                }
                case "secret" -> {
                    return Sensitivity.SECRET;
                }
                case "pseudo" -> {
                    return Sensitivity.PSEUDO;
                }
                default -> {
                }
            }
        }
        return Sensitivity.NONE;
    }

    private static boolean hasAnnotation(List<AnnotationAst> anns, String name) {
        for (AnnotationAst a : anns) {
            if (a.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String findAnnotationArg(List<AnnotationAst> anns, String name) {
        for (AnnotationAst a : anns) {
            if (a.name().equals(name)) {
                return a.arg();
            }
        }
        return null;
    }

    public static Map<String, PortSpec> createBuiltinPorts() {
        Map<String, PortSpec> map = new LinkedHashMap<>();
        HirType tvarT = new HirType.TypeVar("T");

        VariantSpec badReq = new VariantSpec("BadRequest", List.of(field("msg", HirType.STR)));
        VariantSpec invalid = new VariantSpec("Invalid", List.of(
                field("errors", new HirType.ListType(HirType.SpecialType.FIELD_VIOLATION))));
        VariantSpec unauth = new VariantSpec("Unauthorized", List.of(field("msg", HirType.STR)));

        Map<String, List<PortOpSpec>> httpOps = new LinkedHashMap<>();
        httpOps.put("bind", List.of(new PortOpSpec(
                "bind", List.of("T"), List.of(field("source", HirType.STR)), tvarT, List.of(badReq, invalid), List.of())));
        httpOps.put("bindOpt", List.of(new PortOpSpec(
                "bindOpt", List.of("T"), List.of(field("source", HirType.STR)),
                new HirType.OptType(tvarT), List.of(badReq, invalid), List.of())));
        httpOps.put("parseBody", List.of(new PortOpSpec(
                "parseBody", List.of(), List.of(),
                HirType.UNIT, List.of(badReq), List.of())));
        httpOps.put("requireAuth", List.of(new PortOpSpec(
                "requireAuth", List.of(), List.of(), HirType.UUID, List.of(unauth), List.of())));
        httpOps.put("optionalAuth", List.of(new PortOpSpec(
                "optionalAuth", List.of(), List.of(), new HirType.OptType(HirType.UUID), List.of(), List.of())));
        httpOps.put("reply", List.of(
                new PortOpSpec("reply", List.of(), List.of(field("status", HirType.INT), field("body", HirType.ANY)),
                        HirType.SpecialType.HTTP_OUT, List.of(), List.of()),
                new PortOpSpec("reply", List.of(), List.of(
                        field("status", HirType.INT),
                        field("body", HirType.ANY),
                        field("headers", new HirType.MapType(HirType.STR, HirType.STR))),
                        HirType.SpecialType.HTTP_OUT, List.of(), List.of())
        ));
        httpOps.put("empty", List.of(
                new PortOpSpec("empty", List.of(), List.of(field("status", HirType.INT)),
                        HirType.SpecialType.HTTP_OUT, List.of(), List.of())
        ));
        httpOps.put("fail", List.of(
                new PortOpSpec("fail", List.of(), List.of(
                        field("status", HirType.INT), field("code", HirType.STR), field("detail", HirType.ANY)),
                        HirType.SpecialType.HTTP_OUT, List.of(), List.of()),
                new PortOpSpec("fail", List.of(), List.of(
                        field("status", HirType.INT),
                        field("code", HirType.STR),
                        field("category", HirType.STR),
                        field("msg", HirType.STR),
                        field("errors", new HirType.ListType(HirType.SpecialType.FIELD_VIOLATION))),
                        HirType.SpecialType.HTTP_OUT, List.of(), List.of())
        ));
        map.put("Http", new PortSpec("Http", true, null, httpOps));

        Map<String, List<PortOpSpec>> authOps = new LinkedHashMap<>();
        authOps.put("hashPassword", List.of(new PortOpSpec(
                "hashPassword", List.of(),
                List.of(new FieldSpec("raw", HirType.STR, null, Sensitivity.SECRET, false, null)),
                HirType.STR, List.of(), List.of())));
        authOps.put("verifyPassword", List.of(new PortOpSpec(
                "verifyPassword", List.of(),
                List.of(new FieldSpec("raw", HirType.STR, null, Sensitivity.SECRET, false, null),
                        new FieldSpec("hash", HirType.STR, null, Sensitivity.SECRET, false, null)),
                HirType.BOOL, List.of(), List.of())));
        authOps.put("issueToken", List.of(new PortOpSpec(
                "issueToken", List.of(), List.of(field("userId", HirType.UUID)),
                HirType.STR, List.of(), List.of())));
        authOps.put("verifyToken", List.of(new PortOpSpec(
                "verifyToken", List.of(),
                List.of(new FieldSpec("token", HirType.STR, null, Sensitivity.SECRET, false, null)),
                HirType.UUID, List.of(unauth), List.of())));
        map.put("Auth", new PortSpec("Auth", true, null, authOps));

        VariantSpec uqErr = new VariantSpec("Unique", List.of(field("constraint", HirType.STR)));
        VariantSpec ckErr = new VariantSpec("Check", List.of(field("constraint", HirType.STR)));
        VariantSpec fkErr = new VariantSpec("FkConflict", List.of(field("constraint", HirType.STR)));
        VariantSpec notFoundErr = new VariantSpec("NotFound", List.of());
        VariantSpec conflictErr = new VariantSpec("Conflict", List.of(field("actualVer", HirType.INT)));
        VariantSpec dbIoErr = new VariantSpec("DbIo", List.of(field("msg", HirType.STR)));

        Map<String, List<PortOpSpec>> dbOps = new LinkedHashMap<>();
        dbOps.put("insert", List.of(
                new PortOpSpec("insert", List.of("T"),
                        List.of(field("table", HirType.STR), field("row", tvarT)),
                        tvarT, List.of(uqErr, dbIoErr), List.of(ckErr)),
                new PortOpSpec("insert", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("row", tvarT)),
                        tvarT, List.of(uqErr, dbIoErr), List.of(ckErr))
        ));
        dbOps.put("upsert", List.of(
                new PortOpSpec("upsert", List.of("T"),
                        List.of(field("table", HirType.STR), field("conflictCol", HirType.STR), field("row", tvarT)),
                        tvarT, List.of(dbIoErr), List.of(ckErr)),
                new PortOpSpec("upsert", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("conflictCol", HirType.STR), field("row", tvarT)),
                        tvarT, List.of(dbIoErr), List.of(ckErr))
        ));
        dbOps.put("sumInt", List.of(
                new PortOpSpec("sumInt", List.of(),
                        List.of(field("table", HirType.STR), field("column", HirType.STR), field("filter", HirType.ANY)),
                        HirType.INT, List.of(dbIoErr), List.of()),
                new PortOpSpec("sumInt", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("column", HirType.STR), field("filter", HirType.ANY)),
                        HirType.INT, List.of(dbIoErr), List.of())
        ));
        dbOps.put("sumDec", List.of(
                new PortOpSpec("sumDec", List.of(),
                        List.of(field("table", HirType.STR), field("column", HirType.STR), field("filter", HirType.ANY)),
                        HirType.DEC, List.of(dbIoErr), List.of()),
                new PortOpSpec("sumDec", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("column", HirType.STR), field("filter", HirType.ANY)),
                        HirType.DEC, List.of(dbIoErr), List.of())
        ));
        dbOps.put("get", List.of(
                new PortOpSpec("get", List.of("T"),
                        List.of(field("table", HirType.STR), field("id", HirType.UUID)),
                        tvarT, List.of(notFoundErr, dbIoErr), List.of()),
                new PortOpSpec("get", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("id", HirType.UUID)),
                        tvarT, List.of(notFoundErr, dbIoErr), List.of())
        ));
        dbOps.put("getBy", List.of(
                new PortOpSpec("getBy", List.of("T"),
                        List.of(field("table", HirType.STR), field("field", HirType.STR), field("val", HirType.ANY)),
                        tvarT, List.of(notFoundErr, dbIoErr), List.of()),
                new PortOpSpec("getBy", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("field", HirType.STR), field("val", HirType.ANY)),
                        tvarT, List.of(notFoundErr, dbIoErr), List.of())
        ));
        dbOps.put("queryPage", List.of(
                new PortOpSpec("queryPage", List.of("T"),
                        List.of(field("table", HirType.STR), field("filter", HirType.ANY),
                                field("page", HirType.INT), field("size", HirType.INT)),
                        new HirType.PageType(tvarT), List.of(dbIoErr), List.of()),
                new PortOpSpec("queryPage", List.of("T"),
                        List.of(field("table", HirType.STR), field("filter", HirType.ANY),
                                field("orderBy", HirType.STR), field("page", HirType.INT), field("size", HirType.INT)),
                        new HirType.PageType(tvarT), List.of(dbIoErr), List.of())
        ));
        dbOps.put("queryList", List.of(
                new PortOpSpec("queryList", List.of("T"),
                        List.of(field("table", HirType.STR), field("filter", HirType.ANY), field("orderBy", HirType.STR)),
                        new HirType.ListType(tvarT), List.of(dbIoErr), List.of()),
                new PortOpSpec("queryList", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("filter", HirType.ANY), field("orderBy", HirType.STR)),
                        new HirType.ListType(tvarT), List.of(dbIoErr), List.of())
        ));
        dbOps.put("updateOptimistic", List.of(
                new PortOpSpec("updateOptimistic", List.of("T"),
                        List.of(field("table", HirType.STR), field("id", HirType.UUID),
                                field("expectedVer", HirType.INT), field("row", HirType.ANY)),
                        tvarT, List.of(notFoundErr, conflictErr, dbIoErr), List.of(uqErr, ckErr)),
                new PortOpSpec("updateOptimistic", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("id", HirType.UUID),
                                field("expectedVer", HirType.INT), field("row", HirType.ANY)),
                        tvarT, List.of(notFoundErr, conflictErr, dbIoErr), List.of(uqErr, ckErr))
        ));
        dbOps.put("updateBy", List.of(
                new PortOpSpec("updateBy", List.of("T"),
                        List.of(field("table", HirType.STR), field("id", HirType.UUID), field("patch", HirType.ANY)),
                        tvarT, List.of(notFoundErr, dbIoErr), List.of(uqErr, ckErr)),
                new PortOpSpec("updateBy", List.of("T"),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("id", HirType.UUID), field("patch", HirType.ANY)),
                        tvarT, List.of(notFoundErr, dbIoErr), List.of(uqErr, ckErr))
        ));
        dbOps.put("deleteById", List.of(
                new PortOpSpec("deleteById", List.of(),
                        List.of(field("table", HirType.STR), field("id", HirType.UUID)),
                        HirType.UNIT, List.of(notFoundErr, dbIoErr), List.of(fkErr)),
                new PortOpSpec("deleteById", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("id", HirType.UUID)),
                        HirType.UNIT, List.of(notFoundErr, dbIoErr), List.of(fkErr))
        ));
        dbOps.put("deleteBy", List.of(
                new PortOpSpec("deleteBy", List.of(),
                        List.of(field("table", HirType.STR), field("filter", HirType.ANY)),
                        HirType.INT, List.of(dbIoErr), List.of(fkErr)),
                new PortOpSpec("deleteBy", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("filter", HirType.ANY)),
                        HirType.INT, List.of(dbIoErr), List.of(fkErr))
        ));
        dbOps.put("link", List.of(
                new PortOpSpec("link", List.of(),
                        List.of(field("joinTable", HirType.STR), field("leftCol", HirType.STR), field("leftId", HirType.ANY),
                                field("rightCol", HirType.STR), field("rightVal", HirType.ANY)),
                        HirType.BOOL, List.of(dbIoErr), List.of()),
                new PortOpSpec("link", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("joinTable", HirType.STR), field("leftCol", HirType.STR), field("leftId", HirType.ANY),
                                field("rightCol", HirType.STR), field("rightVal", HirType.ANY)),
                        HirType.BOOL, List.of(dbIoErr), List.of())
        ));
        dbOps.put("unlink", List.of(
                new PortOpSpec("unlink", List.of(),
                        List.of(field("joinTable", HirType.STR), field("leftCol", HirType.STR), field("leftId", HirType.ANY),
                                field("rightCol", HirType.STR), field("rightVal", HirType.ANY)),
                        HirType.BOOL, List.of(dbIoErr), List.of()),
                new PortOpSpec("unlink", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("joinTable", HirType.STR), field("leftCol", HirType.STR), field("leftId", HirType.ANY),
                                field("rightCol", HirType.STR), field("rightVal", HirType.ANY)),
                        HirType.BOOL, List.of(dbIoErr), List.of())
        ));
        dbOps.put("exists", List.of(
                new PortOpSpec("exists", List.of(),
                        List.of(field("table", HirType.STR), field("filter", HirType.ANY)),
                        HirType.BOOL, List.of(dbIoErr), List.of()),
                new PortOpSpec("exists", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("filter", HirType.ANY)),
                        HirType.BOOL, List.of(dbIoErr), List.of())
        ));
        dbOps.put("count", List.of(
                new PortOpSpec("count", List.of(),
                        List.of(field("table", HirType.STR), field("filter", HirType.ANY)),
                        new HirType.PrimType(PrimKind.INT, new RefinementSpec(null, null, null, null, null, null, null, null, 0L, null)),
                        List.of(dbIoErr), List.of()),
                new PortOpSpec("count", List.of(),
                        List.of(field("tx", HirType.SpecialType.TX), field("table", HirType.STR), field("filter", HirType.ANY)),
                        new HirType.PrimType(PrimKind.INT, new RefinementSpec(null, null, null, null, null, null, null, null, 0L, null)),
                        List.of(dbIoErr), List.of())
        ));
        dbOps.put("distinctStrings", List.of(
                new PortOpSpec("distinctStrings", List.of(),
                        List.of(field("table", HirType.STR), field("col", HirType.STR)),
                        new HirType.ListType(HirType.STR), List.of(dbIoErr), List.of())
        ));
        dbOps.put("containsOpt", List.of(
                new PortOpSpec("containsOpt", List.of(),
                        List.of(field("val", new HirType.OptType(HirType.STR))),
                        HirType.ANY, List.of(), List.of())
        ));
        dbOps.put("favoritedByOpt", List.of(
                new PortOpSpec("favoritedByOpt", List.of(),
                        List.of(field("username", new HirType.OptType(HirType.STR))),
                        HirType.ANY, List.of(), List.of())
        ));
        dbOps.put("followedBy", List.of(
                new PortOpSpec("followedBy", List.of(),
                        List.of(field("followerId", HirType.UUID)),
                        HirType.ANY, List.of(), List.of())
        ));
        dbOps.put("txBegin", List.of(
                new PortOpSpec("txBegin", List.of(), List.of(),
                        HirType.SpecialType.TX, List.of(dbIoErr), List.of())
        ));
        dbOps.put("txCommit", List.of(
                new PortOpSpec("txCommit", List.of(), List.of(field("tx", HirType.SpecialType.TX)),
                        HirType.BOOL, List.of(dbIoErr), List.of())
        ));
        map.put("Db", new PortSpec("Db", true, null, dbOps));

        VariantSpec fsIoErr = new VariantSpec("FsIo", List.of(field("errno", HirType.STR), field("msg", HirType.STR)));
        Map<String, List<PortOpSpec>> fsOps = new LinkedHashMap<>();
        fsOps.put("writeAtomic", List.of(
                new PortOpSpec("writeAtomic", List.of(),
                        List.of(field("fileName", HirType.STR), field("data", HirType.ANY)),
                        new HirType.PrimType(PrimKind.INT, new RefinementSpec(null, null, null, null, null, null, null, null, 0L, null)),
                        List.of(fsIoErr), List.of())
        ));
        map.put("Fs", new PortSpec("Fs", true, null, fsOps));

        map.put("Clock", new PortSpec("Clock", true, null, Map.of(
                "now", List.of(new PortOpSpec("now", List.of(), List.of(), HirType.TIME, List.of(), List.of()))
        )));
        map.put("Id", new PortSpec("Id", true, null, Map.of(
                "uuid", List.of(new PortOpSpec("uuid", List.of(), List.of(), HirType.UUID, List.of(), List.of()))
        )));
        map.put("Hash", new PortSpec("Hash", true, null, Map.of(
                "sha256Hex", List.of(new PortOpSpec("sha256Hex", List.of(), List.of(field("data", HirType.ANY)),
                        new HirType.PrimType(PrimKind.STR, new RefinementSpec(64, 64, null, null, null, null, null, null, null, null)),
                        List.of(), List.of()))
        )));
        Map<String, List<PortOpSpec>> codecOps = new LinkedHashMap<>();
        codecOps.put("toJson", List.of(
                new PortOpSpec("toJson", List.of(), List.of(field("data", HirType.ANY)),
                        HirType.BYTES, List.of(), List.of())
        ));
        codecOps.put("toCsv", List.of(
                new PortOpSpec("toCsv", List.of(),
                        List.of(field("row", HirType.ANY), field("cols", new HirType.ListType(HirType.STR))),
                        HirType.BYTES, List.of(), List.of())
        ));
        codecOps.put("toMarkdown", List.of(
                new PortOpSpec("toMarkdown", List.of(),
                        List.of(field("doc", HirType.ANY)),
                        HirType.BYTES, List.of(), List.of())
        ));
        map.put("Codec", new PortSpec("Codec", true, null, codecOps));

        Map<String, List<PortOpSpec>> strOps = new LinkedHashMap<>();
        strOps.put("slugify", List.of(
                new PortOpSpec("slugify", List.of(), List.of(field("text", HirType.STR)),
                        HirType.STR, List.of(), List.of())
        ));
        strOps.put("readingTimeMinutes", List.of(
                new PortOpSpec("readingTimeMinutes", List.of(), List.of(field("body", HirType.STR)),
                        new HirType.PrimType(PrimKind.INT, new RefinementSpec(null, null, null, null, null, null, null, null, 1L, null)),
                        List.of(), List.of())
        ));
        strOps.put("lower", List.of(
                new PortOpSpec("lower", List.of(), List.of(field("text", HirType.STR)),
                        HirType.STR, List.of(), List.of())
        ));
        strOps.put("trim", List.of(
                new PortOpSpec("trim", List.of(), List.of(field("text", HirType.STR)),
                        HirType.STR, List.of(), List.of())
        ));
        map.put("Str", new PortSpec("Str", true, null, strOps));
        return map;
    }

    private static FieldSpec field(String name, HirType type) {
        return new FieldSpec(name, type, null, Sensitivity.NONE, false, null);
    }
}
