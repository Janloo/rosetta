package dev.rosetta.compiler.backend.jvm;

import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyStmtAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.hir.HirType;
import dev.rosetta.compiler.hir.HirType.FieldSpec;
import dev.rosetta.compiler.hir.HirType.PrimKind;
import dev.rosetta.compiler.hir.HirType.RefinementSpec;
import dev.rosetta.compiler.hir.HirType.VariantSpec;
import dev.rosetta.compiler.lir.LirModule;
import dev.rosetta.compiler.mir.MirModule.EvidenceCallSpec;
import dev.rosetta.compiler.mir.MirModule.MirArtifact;
import dev.rosetta.compiler.mir.MirModule.MirNode;
import dev.rosetta.runtime.core.Sensitivity;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Direct JVM 21 LTS ({@code Opcodes.V21 = 65}) bytecode emitter using {@code org.ow2.asm:asm:9.9}
 * with {@code COMPUTE_FRAMES | COMPUTE_MAXS} and ClassLoader-aware frame resolution.
 */
public final class AsmClassfileBackend implements ClassfileBackend {

    private static final String OBJ = "java/lang/Object";
    private static final String OBJ_DESC = "Ljava/lang/Object;";
    private static final String STR_DESC = "Ljava/lang/String;";
    private static final String EV_INT = "dev/rosetta/runtime/port/EvidenceVector";
    private static final String EV_DESC = "Ldev/rosetta/runtime/port/EvidenceVector;";
    private static final String TRACE_INT = "dev/rosetta/runtime/diag/ExecutionTraceBuffer";
    private static final String TRACE_DESC = "Ldev/rosetta/runtime/diag/ExecutionTraceBuffer;";
    private static final String INVOKER_INT = "dev/rosetta/runtime/core/ArtifactInvoker";
    private static final String INVOKER_DESC = "Ldev/rosetta/runtime/core/ArtifactInvoker;";
    private static final String OUTCOME_INT = "dev/rosetta/runtime/core/Outcome";
    private static final String OUTCOME_DESC = "Ldev/rosetta/runtime/core/Outcome;";
    private static final String ERR_INT = "dev/rosetta/runtime/core/Outcome$Err";
    private static final String ERR_DESC = "Ldev/rosetta/runtime/core/Outcome$Err;";
    private static final String OPT_INT = "dev/rosetta/runtime/core/Opt";
    private static final String OPT_DESC = "Ldev/rosetta/runtime/core/Opt;";
    private static final String SCHEMA_INT = "dev/rosetta/runtime/core/SchemaDescriptor";
    private static final String SCHEMA_DESC = "Ldev/rosetta/runtime/core/SchemaDescriptor;";
    private static final String SCHEMA_BUILDER_INT = "dev/rosetta/runtime/core/SchemaDescriptor$Builder";
    private static final String FIELD_INT = "dev/rosetta/runtime/core/FieldDescriptor";
    private static final String FIELD_DESC = "Ldev/rosetta/runtime/core/FieldDescriptor;";
    private static final String FIELD_BUILDER_INT = "dev/rosetta/runtime/core/FieldDescriptor$Builder";
    private static final String FIELD_KIND_INT = "dev/rosetta/runtime/core/FieldKind";
    private static final String SENS_INT = "dev/rosetta/runtime/core/Sensitivity";
    private static final String VALUES_INT = "dev/rosetta/runtime/core/Values";

    @Override
    public CompiledJvmUnit emit(LirModule lir) {
        String internalPkg = "rosetta/gen/" + sanitizeIdent(lir.moduleName());
        String rtInternal = internalPkg + "/$RosettaRt";
        String rtHelperInner = rtInternal + "$DeterministicJsonExtPort";
        String schemasInternal = internalPkg + "/$Schemas";
        String mainInternal = internalPkg + "/Main";

        Set<String> generatedInternals = new HashSet<>();
        generatedInternals.add(rtInternal);
        generatedInternals.add(rtHelperInner);
        generatedInternals.add(schemasInternal);
        generatedInternals.add(mainInternal);

        Map<String, String> artifactBinaryNames = new LinkedHashMap<>();
        Map<String, String> artifactInternals = new LinkedHashMap<>();
        for (MirArtifact art : lir.artifacts()) {
            String clsInternal = internalPkg + "/Artifact_" + sanitizeIdent(art.ast().qualifiedName());
            generatedInternals.add(clsInternal);
            artifactInternals.put(art.ast().qualifiedName(), clsInternal);
            artifactBinaryNames.put(art.ast().qualifiedName(), clsInternal.replace('/', '.'));
        }

        // Collect all record schemas + synthetic path-param schemas needed by Http.bind
        Map<String, HirType.RecordType> schemaRegistry = collectAllRuntimeSchemas(lir);

        Map<String, byte[]> classFiles = new LinkedHashMap<>();
        emitRemappedRuntimeSupport(rtInternal, generatedInternals, classFiles);
        classFiles.put(schemasInternal + ".class", emitSchemasClass(schemasInternal, schemaRegistry, generatedInternals));

        for (MirArtifact art : lir.artifacts()) {
            String artInternal = artifactInternals.get(art.ast().qualifiedName());
            byte[] bytes = emitArtifactClass(
                    artInternal,
                    rtInternal,
                    schemasInternal,
                    art,
                    lir.hir().schemas(),
                    schemaRegistry,
                    generatedInternals
            );
            CapabilityBytecodeVerifier.verifyClass(bytes);
            classFiles.put(artInternal + ".class", bytes);
        }

        byte[] mainBytes = emitMainClass(
                mainInternal,
                rtInternal,
                schemasInternal,
                lir,
                artifactInternals,
                schemaRegistry,
                generatedInternals
        );
        classFiles.put(mainInternal + ".class", mainBytes);

        return new CompiledJvmUnit(
                lir.moduleName(),
                internalPkg,
                mainInternal.replace('/', '.'),
                artifactBinaryNames,
                classFiles,
                lir.dagIndex(),
                lir.ddlSql()
        );
    }

    private static Map<String, HirType.RecordType> collectAllRuntimeSchemas(LirModule lir) {
        Map<String, HirType.RecordType> out = new LinkedHashMap<>();
        for (Map.Entry<String, HirType> e : lir.hir().schemas().entrySet()) {
            if (e.getValue() instanceof HirType.RecordType rec) {
                out.put(schemaFieldId(e.getKey()), rec);
            }
        }
        // Synthesize 1-field schemas for scalar path binds like Http.bind[uuid]("path.id")
        for (MirArtifact art : lir.artifacts()) {
            for (MirNode n : art.nodes()) {
                EvidenceCallSpec ev = n.evidenceCall();
                if (ev != null && "Http".equals(ev.portName())
                        && ("bind".equals(ev.opName()) || "bindOpt".equals(ev.opName()))
                        && !ev.args().isEmpty()
                        && ev.args().get(0) instanceof ExprAst.LiteralExpr(LiteralAst.StrLit(String src))
                        && src.startsWith("path.")
                        && ev.typeArg() != null
                        && !(ev.typeArg() instanceof HirType.RecordType)) {
                    String param = src.substring(5);
                    String key = syntheticPathSchemaKey(param, ev.typeArg());
                    out.putIfAbsent(key, new HirType.RecordType(
                            key,
                            null,
                            false,
                            List.of(new FieldSpec(param, ev.typeArg(), null, Sensitivity.NONE, false, null))
                    ));
                }
            }
        }
        return out;
    }

    private static String syntheticPathSchemaKey(String param, HirType type) {
        return "PATH_" + sanitizeIdent(param) + "_" + sanitizeIdent(type.display());
    }

    private static String schemaFieldId(String name) {
        return "S_" + sanitizeIdent(name);
    }

    private static void emitRemappedRuntimeSupport(
            String rtInternal,
            Set<String> generatedInternals,
            Map<String, byte[]> outClasses
    ) {
        String tplOwner = RuntimeSupportTemplate.class.getName().replace('.', '/');
        String tplInner = tplOwner + "$DeterministicJsonExtPort";
        Map<String, String> mapping = Map.of(
                tplOwner, rtInternal,
                tplInner, rtInternal + "$DeterministicJsonExtPort"
        );
        SimpleRemapper remapper = new SimpleRemapper(Opcodes.ASM9, mapping);

        outClasses.put(rtInternal + ".class", remapResource(tplOwner + ".class", remapper, generatedInternals));
        outClasses.put(rtInternal + "$DeterministicJsonExtPort.class",
                remapResource(tplInner + ".class", remapper, generatedInternals));
    }

    private static byte[] remapResource(
            String resourceName,
            SimpleRemapper remapper,
            Set<String> generatedInternals
    ) {
        try (InputStream in = AsmClassfileBackend.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (in == null) {
                throw new IllegalStateException("Missing runtime support template class: " + resourceName);
            }
            ClassReader reader = new ClassReader(in.readAllBytes());
            ClassWriter cw = createWriter(generatedInternals);
            ClassVisitor stripper = new ClassVisitor(Opcodes.ASM9, new ClassRemapper(cw, remapper)) {
                @Override
                public void visitSource(String source, String debug) {
                    super.visitSource("$RosettaRt.ros", null);
                }
            };
            reader.accept(stripper, ClassReader.EXPAND_FRAMES);
            return cw.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed remapping " + resourceName, ex);
        }
    }

    private static byte[] emitSchemasClass(
            String schemasInternal,
            Map<String, HirType.RecordType> schemas,
            Set<String> generatedInternals
    ) {
        ClassWriter cw = createWriter(generatedInternals);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                schemasInternal, null, OBJ, null);
        cw.visitSource("$Schemas.ros", null);

        for (String fieldKey : schemas.keySet()) {
            cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    fieldKey, SCHEMA_DESC, null, null).visitEnd();
        }

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, OBJ, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        for (Map.Entry<String, HirType.RecordType> entry : schemas.entrySet()) {
            emitSchemaDescriptorBuild(clinit, entry.getValue());
            clinit.visitFieldInsn(Opcodes.PUTSTATIC, schemasInternal, entry.getKey(), SCHEMA_DESC);
        }
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void emitSchemaDescriptorBuild(MethodVisitor mv, HirType.RecordType rec) {
        mv.visitLdcInsn(rec.name());
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, SCHEMA_INT, "builder",
                "(Ljava/lang/String;)L" + SCHEMA_BUILDER_INT + ";", false);
        if (rec.tableName() != null) {
            mv.visitLdcInsn(rec.tableName());
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SCHEMA_BUILDER_INT, "tableName",
                    "(Ljava/lang/String;)L" + SCHEMA_BUILDER_INT + ";", false);
        }
        if (rec.linear()) {
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SCHEMA_BUILDER_INT, "linear",
                    "(Z)L" + SCHEMA_BUILDER_INT + ";", false);
        }
        if (rec.open()) {
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SCHEMA_BUILDER_INT, "additionalPropertiesAllowed",
                    "(Z)L" + SCHEMA_BUILDER_INT + ";", false);
        }
        for (FieldSpec fs : rec.fields()) {
            emitFieldDescriptorBuild(mv, fs);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SCHEMA_BUILDER_INT, "field",
                    "(" + FIELD_DESC + ")L" + SCHEMA_BUILDER_INT + ";", false);
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SCHEMA_BUILDER_INT, "build", "()" + SCHEMA_DESC, false);
    }

    private static void emitFieldDescriptorBuild(MethodVisitor mv, FieldSpec fs) {
        if (fs.type() instanceof HirType.OptType opt) {
            mv.visitLdcInsn(fs.name());
            mv.visitFieldInsn(Opcodes.GETSTATIC, FIELD_KIND_INT, "OPT", "L" + FIELD_KIND_INT + ";");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, FIELD_INT, "builder",
                    "(Ljava/lang/String;L" + FIELD_KIND_INT + ";)L" + FIELD_BUILDER_INT + ";", false);
            emitFieldDescriptorBuild(mv, new FieldSpec(fs.name(), opt.element(), null, fs.sensitivity(), false, null));
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "elementDescriptor",
                    "(" + FIELD_DESC + ")L" + FIELD_BUILDER_INT + ";", false);
            if (fs.sensitivity() != Sensitivity.NONE) {
                mv.visitFieldInsn(Opcodes.GETSTATIC, SENS_INT, fs.sensitivity().name(), "L" + SENS_INT + ";");
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "sensitivity",
                        "(L" + SENS_INT + ";)L" + FIELD_BUILDER_INT + ";", false);
            }
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "build", "()" + FIELD_DESC, false);
            return;
        }

        String kindEnum = mapFieldKindName(fs.type());
        mv.visitLdcInsn(fs.name());
        mv.visitFieldInsn(Opcodes.GETSTATIC, FIELD_KIND_INT, kindEnum, "L" + FIELD_KIND_INT + ";");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, FIELD_INT, "builder",
                "(Ljava/lang/String;L" + FIELD_KIND_INT + ";)L" + FIELD_BUILDER_INT + ";", false);

        boolean required = fs.defaultValue() == null;
        pushBool(mv, required);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "required",
                "(Z)L" + FIELD_BUILDER_INT + ";", false);

        if (fs.defaultValue() != null) {
            pushBoxedConstant(mv, fs.defaultValue());
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "defaultValue",
                    "(Ljava/lang/Object;)L" + FIELD_BUILDER_INT + ";", false);
        }

        if (fs.type() instanceof HirType.PrimType p) {
            RefinementSpec r = p.refinement();
            if (r.minLen() != null) {
                pushBoxedInt(mv, r.minLen());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "minLen",
                        "(Ljava/lang/Integer;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.maxLen() != null) {
                pushBoxedInt(mv, r.maxLen());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "maxLen",
                        "(Ljava/lang/Integer;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.regex() != null) {
                mv.visitLdcInsn(r.regex());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "pattern",
                        "(Ljava/lang/String;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.minInt() != null) {
                pushBoxedLong(mv, r.minInt());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "minInt",
                        "(Ljava/lang/Long;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.maxInt() != null) {
                pushBoxedLong(mv, r.maxInt());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "maxInt",
                        "(Ljava/lang/Long;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.minDec() != null) {
                pushBigDecimal(mv, r.minDec());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "minDec",
                        "(Ljava/math/BigDecimal;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.exclusiveMinDec() != null) {
                pushBigDecimal(mv, r.exclusiveMinDec());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "exclusiveMinDec",
                        "(Ljava/math/BigDecimal;)L" + FIELD_BUILDER_INT + ";", false);
            }
            if (r.maxDec() != null) {
                pushBigDecimal(mv, r.maxDec());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "maxDec",
                        "(Ljava/math/BigDecimal;)L" + FIELD_BUILDER_INT + ";", false);
            }
        } else if (fs.type() instanceof HirType.EnumType en) {
            pushStringList(mv, en.variants());
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "enumValues",
                    "(Ljava/util/List;)L" + FIELD_BUILDER_INT + ";", false);
        } else if (fs.type() instanceof HirType.ListType lst) {
            emitFieldDescriptorBuild(mv, new FieldSpec(fs.name() + "$elem", lst.element(), null, Sensitivity.NONE, false, null));
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "elementDescriptor",
                    "(" + FIELD_DESC + ")L" + FIELD_BUILDER_INT + ";", false);
        } else if (fs.type() instanceof HirType.RecordType nested) {
            emitSchemaDescriptorBuild(mv, nested);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "nestedSchema",
                    "(" + SCHEMA_DESC + ")L" + FIELD_BUILDER_INT + ";", false);
        }

        if (fs.sensitivity() != Sensitivity.NONE) {
            mv.visitFieldInsn(Opcodes.GETSTATIC, SENS_INT, fs.sensitivity().name(), "L" + SENS_INT + ";");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "sensitivity",
                    "(L" + SENS_INT + ";)L" + FIELD_BUILDER_INT + ";", false);
        }
        if (fs.primaryKey()) {
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "primaryKey",
                    "(Z)L" + FIELD_BUILDER_INT + ";", false);
        }
        if (fs.uniqueConstraint() != null) {
            mv.visitLdcInsn(fs.uniqueConstraint());
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "uniqueConstraint",
                    "(Ljava/lang/String;)L" + FIELD_BUILDER_INT + ";", false);
        }
        if (fs.internal()) {
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "internal",
                    "(Z)L" + FIELD_BUILDER_INT + ";", false);
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FIELD_BUILDER_INT, "build", "()" + FIELD_DESC, false);
    }

    private static String mapFieldKindName(HirType type) {
        return switch (type) {
            case HirType.PrimType p -> switch (p.kind()) {
                case STR, ANY, UNIT -> "STR";
                case INT -> "INT";
                case DEC -> "DEC";
                case BOOL -> "BOOL";
                case UUID -> "UUID";
                case TIME -> "TIME";
                case DATE -> "DATE";
                case BYTES -> "BYTES";
            };
            case HirType.EnumType ignored -> "ENUM";
            case HirType.ListType ignored -> "LIST";
            case HirType.RecordType ignored -> "RECORD";
            default -> "STR";
        };
    }

    private static byte[] emitArtifactClass(
            String artInternal,
            String rtInternal,
            String schemasInternal,
            MirArtifact art,
            Map<String, HirType> moduleSchemas,
            Map<String, HirType.RecordType> schemaRegistry,
            Set<String> generatedInternals
    ) {
        ClassWriter cw = createWriter(generatedInternals);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                artInternal, null, OBJ, new String[]{INVOKER_INT});
        cw.visitSource(art.ast().qualifiedName() + ".ros", null);

        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "INSTANCE", INVOKER_DESC, null, null).visitEnd();

        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitTypeInsn(Opcodes.NEW, artInternal);
        clinit.visitInsn(Opcodes.DUP);
        clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, artInternal, "<init>", "()V", false);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, artInternal, "INSTANCE", INVOKER_DESC);
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, OBJ, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        Set<String> enumConstants = new HashSet<>();
        for (HirType t : moduleSchemas.values()) {
            if (t instanceof HirType.EnumType en) {
                enumConstants.addAll(en.variants());
            }
        }

        MethodVisitor mv = cw.visitMethod(
                Opcodes.ACC_PUBLIC,
                "invoke",
                "(" + EV_DESC + TRACE_DESC + OBJ_DESC + ")" + OBJ_DESC,
                null,
                null
        );
        mv.visitCode();

        // Slot 0=this, 1=ports, 2=trace, 3=triggerInput
        EmitCtx ctx = new EmitCtx(rtInternal, schemasInternal, schemaRegistry, enumConstants, 4);

        // Bind CallTrigger parameters if present
        if (art.ast().trigger() instanceof TriggerAst.CallTrigger call) {
            List<ParamDeclAst> params = call.params();
            for (int i = 0; i < params.size(); i++) {
                ParamDeclAst p = params.get(i);
                int slot = ctx.allocLocal(p.name());
                mv.visitVarInsn(Opcodes.ALOAD, 3);
                mv.visitLdcInsn(p.name());
                pushInt(mv, i);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, rtInternal, "extractCallParam",
                        "(Ljava/lang/Object;Ljava/lang/String;I)Ljava/lang/Object;", false);
                mv.visitVarInsn(Opcodes.ASTORE, slot);
            }
        }

        Label txTryStart = null;
        Label txTryEnd = new Label();
        Label txCatchHandler = new Label();

        for (MirNode node : art.nodes()) {
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitLdcInsn(node.id());
            pushInt(mv, node.topoIndex());
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TRACE_INT, "enterNode", "(Ljava/lang/String;I)V", false);

            int nodeSlot = ctx.allocLocal(node.id());

            if (node.astNode().rhs() instanceof NodeRhsAst.GuardRhs g) {
                emitExpr(mv, g.condition(), ctx);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
                Label guardOk = new Label();
                mv.visitJumpInsn(Opcodes.IFNE, guardOk);

                ErrorArmAst arm = node.astNode().errorArms().get(0);
                emitExpr(mv, arm.handler(), ctx);
                emitActiveTxCleanup(mv, ctx);
                mv.visitInsn(Opcodes.ARETURN);

                mv.visitLabel(guardOk);
                mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;");
                emitTraceAndStore(mv, node.id(), node.topoIndex(), nodeSlot);
            } else if (node.evidenceCall() != null) {
                emitEvidenceNode(mv, node, nodeSlot, ctx);
                if (art.linearTxNodes().contains(node.id())) {
                    ctx.activeTxSlots.add(nodeSlot);
                    if (txTryStart == null) {
                        txTryStart = new Label();
                        mv.visitLabel(txTryStart);
                    }
                }
            } else {
                ExprAst rhs = ((NodeRhsAst.ExprRhs) node.astNode().rhs()).expr();
                emitExpr(mv, rhs, ctx);
                emitTraceAndStore(mv, node.id(), node.topoIndex(), nodeSlot);
            }
        }

        emitExpr(mv, art.emitExpr(), ctx);
        if (txTryStart != null) {
            mv.visitLabel(txTryEnd);
            emitActiveTxCleanup(mv, ctx);
        }
        mv.visitInsn(Opcodes.ARETURN);

        if (txTryStart != null) {
            mv.visitTryCatchBlock(txTryStart, txTryEnd, txCatchHandler, null);
            mv.visitLabel(txCatchHandler);
            int exSlot = ctx.allocTemp();
            mv.visitVarInsn(Opcodes.ASTORE, exSlot);
            emitActiveTxCleanup(mv, ctx);
            mv.visitVarInsn(Opcodes.ALOAD, exSlot);
            mv.visitInsn(Opcodes.ATHROW);
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void emitActiveTxCleanup(MethodVisitor mv, EmitCtx ctx) {
        for (Integer txSlot : ctx.activeTxSlots) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, EV_INT, "db",
                    "()Ldev/rosetta/runtime/port/db/DbPort;", false);
            mv.visitVarInsn(Opcodes.ALOAD, txSlot);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "dev/rosetta/runtime/port/db/DbPort",
                    "txRollbackQuietly", "(Ljava/lang/Object;)V", true);
        }
    }

    private static void emitTraceAndStore(MethodVisitor mv, String nodeId, int topoIndex, int targetSlot) {
        int valTmp = targetSlot;
        mv.visitVarInsn(Opcodes.ASTORE, valTmp);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitLdcInsn(nodeId);
        pushInt(mv, topoIndex);
        mv.visitVarInsn(Opcodes.ALOAD, valTmp);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TRACE_INT, "traceNode",
                "(Ljava/lang/String;ILjava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitVarInsn(Opcodes.ASTORE, targetSlot);
    }

    private static void emitEvidenceNode(MethodVisitor mv, MirNode node, int nodeSlot, EmitCtx ctx) {
        EvidenceCallSpec ev = node.evidenceCall();
        boolean returnsOutcome = emitPortCallInvoke(mv, ev, node.astNode().errorArms(), ctx);

        if (!returnsOutcome) {
            emitTraceAndStore(mv, node.id(), node.topoIndex(), nodeSlot);
            return;
        }

        int outcomeSlot = ctx.allocTemp();
        mv.visitVarInsn(Opcodes.ASTORE, outcomeSlot);
        mv.visitVarInsn(Opcodes.ALOAD, outcomeSlot);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, OUTCOME_INT, "isErr", "()Z", true);

        Label okLabel = new Label();
        Label doneLabel = new Label();
        mv.visitJumpInsn(Opcodes.IFEQ, okLabel);

        int errSlot = ctx.allocTemp();
        mv.visitVarInsn(Opcodes.ALOAD, outcomeSlot);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, OUTCOME_INT, "unwrapErr", "()" + ERR_DESC, true);
        mv.visitVarInsn(Opcodes.ASTORE, errSlot);

        List<ErrorArmAst> arms = node.astNode().errorArms();
        for (int i = 0; i < arms.size(); i++) {
            ErrorArmAst arm = arms.get(i);
            boolean isLast = (i == arms.size() - 1);
            Label nextArm = new Label();

            Map<String, Integer> savedLocals = new HashMap<>(ctx.locals);
            if (arm.pattern() instanceof PatternAst.VariantPat vp) {
                if (!isLast) {
                    mv.visitVarInsn(Opcodes.ALOAD, errSlot);
                    mv.visitLdcInsn(vp.name());
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "matchesVariant",
                            "(Ljava/lang/Object;Ljava/lang/String;)Z", false);
                    mv.visitJumpInsn(Opcodes.IFEQ, nextArm);
                }
                VariantSpec vSpec = ev.errorVariants().get(vp.name());
                for (int bIdx = 0; bIdx < vp.bindings().size(); bIdx++) {
                    String bName = vp.bindings().get(bIdx);
                    if (!"_".equals(bName)) {
                        String fieldKey = (vSpec != null && bIdx < vSpec.fields().size())
                                ? vSpec.fields().get(bIdx).name()
                                : null;
                        int bSlot = ctx.allocLocal(bName);
                        mv.visitVarInsn(Opcodes.ALOAD, errSlot);
                        if (fieldKey != null) {
                            mv.visitLdcInsn(fieldKey);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                        }
                        pushInt(mv, bIdx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "extractVariantBinding",
                                "(Ljava/lang/Object;Ljava/lang/String;I)Ljava/lang/Object;", false);
                        mv.visitVarInsn(Opcodes.ASTORE, bSlot);
                    }
                }
            }

            emitExpr(mv, arm.handler(), ctx);
            ctx.locals.clear();
            ctx.locals.putAll(savedLocals);

            if (ev.earlyExitArms()) {
                emitActiveTxCleanup(mv, ctx);
                mv.visitInsn(Opcodes.ARETURN);
            } else {
                mv.visitVarInsn(Opcodes.ASTORE, nodeSlot);
                mv.visitJumpInsn(Opcodes.GOTO, doneLabel);
            }

            if (!isLast) {
                mv.visitLabel(nextArm);
            }
        }

        mv.visitLabel(okLabel);
        mv.visitVarInsn(Opcodes.ALOAD, outcomeSlot);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, OUTCOME_INT, "unwrap", "()Ljava/lang/Object;", true);
        emitTraceAndStore(mv, node.id(), node.topoIndex(), nodeSlot);
        mv.visitLabel(doneLabel);
    }

    /**
     * Emits bytecode for a Port operation call. Returns {@code true} if stack top is {@code Outcome<?>},
     * or {@code false} if stack top is an infallible direct value.
     */
    private static boolean emitPortCallInvoke(
            MethodVisitor mv,
            EvidenceCallSpec ev,
            List<ErrorArmAst> arms,
            EmitCtx ctx
    ) {
        List<ExprAst> args = ev.args();
        if (!ev.builtinPort()) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitLdcInsn(ev.portName());
            mv.visitLdcInsn(ev.opName());
            emitObjectArray(mv, args, ctx);
            pushBool(mv, ev.typeArg() instanceof HirType.OptType);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "extCall",
                    "(" + EV_DESC + "Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;Z)" + OUTCOME_DESC, false);
            return true;
        }

        return switch (ev.portName()) {
            case "Clock" -> {
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, EV_INT, "clock",
                        "()Ldev/rosetta/runtime/port/ClockPort;", false);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "dev/rosetta/runtime/port/ClockPort",
                        "now", "()Ljava/time/Instant;", true);
                yield false;
            }
            case "Id" -> {
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, EV_INT, "id",
                        "()Ldev/rosetta/runtime/port/IdPort;", false);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "dev/rosetta/runtime/port/IdPort",
                        "uuid", "()Ljava/util/UUID;", true);
                yield false;
            }
            case "Hash" -> {
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                emitExpr(mv, args.get(0), ctx);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "hashSha256Hex",
                        "(" + EV_DESC + "Ljava/lang/Object;)Ljava/lang/String;", false);
                yield false;
            }
            case "Codec" -> switch (ev.opName()) {
                case "toJson" -> {
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "codecToJson",
                            "(Ljava/lang/Object;)[B", false);
                    yield false;
                }
                case "toCsv" -> {
                    emitExpr(mv, args.get(0), ctx);
                    emitExpr(mv, args.get(1), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "codecToCsv",
                            "(Ljava/lang/Object;Ljava/lang/Object;)[B", false);
                    yield false;
                }
                case "toMarkdown" -> {
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "codecToMarkdown",
                            "(Ljava/lang/Object;)[B", false);
                    yield false;
                }
                default -> throw new IllegalStateException("Unsupported Codec op: " + ev.opName());
            };
            case "Str" -> switch (ev.opName()) {
                case "slugify" -> {
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "strSlugify",
                            "(Ljava/lang/Object;)Ljava/lang/String;", false);
                    yield false;
                }
                case "readingTimeMinutes" -> {
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "strReadingTimeMinutes",
                            "(Ljava/lang/Object;)Ljava/lang/Integer;", false);
                    yield false;
                }
                case "lower" -> {
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "strLower",
                            "(Ljava/lang/Object;)Ljava/lang/String;", false);
                    yield false;
                }
                case "trim" -> {
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "strTrim",
                            "(Ljava/lang/Object;)Ljava/lang/String;", false);
                    yield false;
                }
                default -> throw new IllegalStateException("Unsupported Str op: " + ev.opName());
            };
            case "Auth" -> switch (ev.opName()) {
                case "hashPassword" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "authHashPassword",
                            "(" + EV_DESC + "Ljava/lang/Object;)Ljava/lang/String;", false);
                    yield false;
                }
                case "verifyPassword" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    emitExpr(mv, args.get(0), ctx);
                    emitExpr(mv, args.get(1), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "authVerifyPassword",
                            "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Boolean;", false);
                    yield false;
                }
                case "issueToken" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "authIssueToken",
                            "(" + EV_DESC + "Ljava/lang/Object;)Ljava/lang/String;", false);
                    yield false;
                }
                case "verifyToken" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "authVerifyToken",
                            "(" + EV_DESC + "Ljava/lang/Object;)" + OUTCOME_DESC, false);
                    yield true;
                }
                default -> throw new IllegalStateException("Unsupported Auth op: " + ev.opName());
            };
            case "Http" -> switch (ev.opName()) {
                case "requireAuth" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitVarInsn(Opcodes.ALOAD, 3);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpRequireAuth",
                            "(" + EV_DESC + "Ljava/lang/Object;)" + OUTCOME_DESC, false);
                    yield true;
                }
                case "optionalAuth" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitVarInsn(Opcodes.ALOAD, 3);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpOptionalAuth",
                            "(" + EV_DESC + "Ljava/lang/Object;)" + OPT_DESC, false);
                    yield false;
                }
                case "bind", "bindOpt" -> {
                    String source = ((ExprAst.LiteralExpr) args.get(0)).literal() instanceof LiteralAst.StrLit s
                            ? s.value()
                            : "body";
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitVarInsn(Opcodes.ALOAD, 3);
                    mv.visitLdcInsn(source);
                    emitSchemaLookupForHttpBind(mv, source, ev.typeArg(), ctx);
                    pushBool(mv, "bindOpt".equals(ev.opName()));
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpBind",
                            "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/String;" + SCHEMA_DESC + "Z)" + OUTCOME_DESC, false);
                    yield true;
                }
                case "parseBody" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitVarInsn(Opcodes.ALOAD, 3);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpParseBody",
                            "(" + EV_DESC + "Ljava/lang/Object;)" + OUTCOME_DESC, false);
                    yield true;
                }
                case "reply" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    emitExpr(mv, args.get(0), ctx);
                    emitExpr(mv, args.get(1), ctx);
                    if (args.size() == 3) {
                        emitExpr(mv, args.get(2), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpReplyHeaders",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ldev/rosetta/runtime/port/http/HttpOut;", false);
                    } else {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpReply",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;)Ldev/rosetta/runtime/port/http/HttpOut;", false);
                    }
                    yield false;
                }
                case "empty" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    emitExpr(mv, args.get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpEmpty",
                            "(" + EV_DESC + "Ljava/lang/Object;)Ldev/rosetta/runtime/port/http/HttpOut;", false);
                    yield false;
                }
                case "fail" -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    for (ExprAst a : args) {
                        emitExpr(mv, a, ctx);
                    }
                    if (args.size() == 5) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpFail5",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ldev/rosetta/runtime/port/http/HttpOut;", false);
                    } else {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "httpFail3",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ldev/rosetta/runtime/port/http/HttpOut;", false);
                    }
                    yield false;
                }
                default -> throw new IllegalStateException("Unsupported Http op: " + ev.opName());
            };
            case "Db" -> {
                boolean checkWired = hasVariantArm(arms, "Check");
                boolean fkWired = hasVariantArm(arms, "FkConflict");
                yield switch (ev.opName()) {
                    case "insert" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 3) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        pushBool(mv, checkWired);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbInsert",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + "Z)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "get" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 3) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbGet",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + ")" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "queryPage" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        emitExpr(mv, args.get(0), ctx);
                        emitExpr(mv, args.get(1), ctx);
                        if (args.size() == 5) {
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                            emitExpr(mv, args.get(4), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbQueryPage",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + ")" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "updateOptimistic" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 5) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                            emitExpr(mv, args.get(4), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        pushBool(mv, checkWired);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbUpdateOptimistic",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + "Z)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "getBy" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 4) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbGetBy",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + ")" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "queryList" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 4) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbQueryList",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + ")" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "updateBy" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 4) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        pushBool(mv, checkWired);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbUpdateBy",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + "Z)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "deleteById" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 3) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                        }
                        pushBool(mv, fkWired);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbDeleteById",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Z)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "deleteBy" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 3) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                        }
                        pushBool(mv, fkWired);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbDeleteBy",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Z)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "link", "unlink" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 6) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                            emitExpr(mv, args.get(4), ctx);
                            emitExpr(mv, args.get(5), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                            emitExpr(mv, args.get(4), ctx);
                        }
                        String rtOp = "link".equals(ev.opName()) ? "dbLink" : "dbUnlink";
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, rtOp,
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "exists", "count" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 3) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                        }
                        String rtOp = "exists".equals(ev.opName()) ? "dbExists" : "dbCount";
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, rtOp,
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "sumInt", "sumDec" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 4) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        }
                        String rtOp = "sumInt".equals(ev.opName()) ? "dbSumInt" : "dbSumDec";
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, rtOp,
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "upsert" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        if (args.size() == 4) {
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                            emitExpr(mv, args.get(3), ctx);
                        } else {
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            emitExpr(mv, args.get(0), ctx);
                            emitExpr(mv, args.get(1), ctx);
                            emitExpr(mv, args.get(2), ctx);
                        }
                        emitSchemaLookup(mv, ev.typeArg(), ctx);
                        pushBool(mv, checkWired);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbUpsert",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;" + SCHEMA_DESC + "Z)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "distinctStrings" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        emitExpr(mv, args.get(0), ctx);
                        emitExpr(mv, args.get(1), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbDistinctStrings",
                                "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "containsOpt" -> {
                        emitExpr(mv, args.get(0), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbContainsOpt",
                                "(Ljava/lang/Object;)Ljava/lang/Object;", false);
                        yield false;
                    }
                    case "favoritedByOpt" -> {
                        emitExpr(mv, args.get(0), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbFavoritedByOpt",
                                "(Ljava/lang/Object;)Ljava/lang/Object;", false);
                        yield false;
                    }
                    case "followedBy" -> {
                        emitExpr(mv, args.get(0), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbFollowedBy",
                                "(Ljava/lang/Object;)Ljava/lang/Object;", false);
                        yield false;
                    }
                    case "txBegin" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbTxBegin",
                                "(" + EV_DESC + ")" + OUTCOME_DESC, false);
                        yield true;
                    }
                    case "txCommit" -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        emitExpr(mv, args.get(0), ctx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "dbTxCommit",
                                "(" + EV_DESC + "Ljava/lang/Object;)" + OUTCOME_DESC, false);
                        yield true;
                    }
                    default -> throw new IllegalStateException("Unsupported Db op: " + ev.opName());
                };
            }
            case "Fs" -> {
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                emitExpr(mv, args.get(0), ctx);
                emitExpr(mv, args.get(1), ctx);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "fsWriteAtomic",
                        "(" + EV_DESC + "Ljava/lang/Object;Ljava/lang/Object;)" + OUTCOME_DESC, false);
                yield true;
            }
            default -> throw new IllegalStateException("Unsupported builtin port: " + ev.portName());
        };
    }

    private static void emitSchemaLookupForHttpBind(
            MethodVisitor mv,
            String source,
            HirType typeArg,
            EmitCtx ctx
    ) {
        if (source.startsWith("path.") && !(typeArg instanceof HirType.RecordType)) {
            String key = syntheticPathSchemaKey(source.substring(5), typeArg);
            mv.visitFieldInsn(Opcodes.GETSTATIC, ctx.schemasInternal, key, SCHEMA_DESC);
            return;
        }
        emitSchemaLookup(mv, typeArg, ctx);
    }

    private static void emitSchemaLookup(MethodVisitor mv, HirType typeArg, EmitCtx ctx) {
        if (typeArg instanceof HirType.RecordType rec) {
            String key = schemaFieldId(rec.name());
            if (ctx.schemaRegistry.containsKey(key)) {
                mv.visitFieldInsn(Opcodes.GETSTATIC, ctx.schemasInternal, key, SCHEMA_DESC);
                return;
            }
        }
        mv.visitInsn(Opcodes.ACONST_NULL);
    }

    private static void emitExpr(MethodVisitor mv, ExprAst expr, EmitCtx ctx) {
        switch (expr) {
            case ExprAst.LiteralExpr lit -> emitLiteral(mv, lit.literal());
            case ExprAst.IdentExpr id -> {
                if ("None".equals(id.name())) {
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, OPT_INT, "none", "()" + OPT_DESC, true);
                } else if (ctx.locals.containsKey(id.name())) {
                    mv.visitVarInsn(Opcodes.ALOAD, ctx.locals.get(id.name()));
                } else if (ctx.enumConstants.contains(id.name())) {
                    mv.visitLdcInsn(id.name());
                } else {
                    mv.visitLdcInsn(id.name());
                }
            }
            case ExprAst.ParenExpr p -> emitExpr(mv, p.inner(), ctx);
            case ExprAst.RecordExpr rec -> {
                if (rec.spread() != null) {
                    emitExpr(mv, rec.spread(), ctx);
                } else {
                    mv.visitInsn(Opcodes.ACONST_NULL);
                }
                pushInt(mv, rec.fields().size() * 2);
                mv.visitTypeInsn(Opcodes.ANEWARRAY, OBJ);
                for (int i = 0; i < rec.fields().size(); i++) {
                    ExprAst.FieldAssignAst fa = rec.fields().get(i);
                    mv.visitInsn(Opcodes.DUP);
                    pushInt(mv, i * 2);
                    mv.visitLdcInsn(fa.name());
                    mv.visitInsn(Opcodes.AASTORE);

                    mv.visitInsn(Opcodes.DUP);
                    pushInt(mv, i * 2 + 1);
                    emitExpr(mv, fa.value(), ctx);
                    mv.visitInsn(Opcodes.AASTORE);
                }
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "buildRecord",
                        "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/util/Map;", false);
            }
            case ExprAst.ListExpr lst -> {
                emitObjectArray(mv, lst.elements(), ctx);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "buildList",
                        "([Ljava/lang/Object;)Ljava/util/List;", false);
            }
            case ExprAst.IfExpr iff -> {
                Label elseLbl = new Label();
                Label endLbl = new Label();
                emitExpr(mv, iff.cond(), ctx);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(Opcodes.IFEQ, elseLbl);
                emitExpr(mv, iff.thenExpr(), ctx);
                mv.visitJumpInsn(Opcodes.GOTO, endLbl);
                mv.visitLabel(elseLbl);
                emitExpr(mv, iff.elseExpr(), ctx);
                mv.visitLabel(endLbl);
            }
            case ExprAst.MatchExpr m -> emitMatchExpr(mv, m, ctx);
            case ExprAst.UnaryExpr un -> {
                emitExpr(mv, un.operand(), ctx);
                if ("!".equals(un.op())) {
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
                    Label trueLbl = new Label();
                    Label endLbl = new Label();
                    mv.visitJumpInsn(Opcodes.IFEQ, trueLbl);
                    mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;");
                    mv.visitJumpInsn(Opcodes.GOTO, endLbl);
                    mv.visitLabel(trueLbl);
                    mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;");
                    mv.visitLabel(endLbl);
                } else {
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "neg",
                            "(Ljava/lang/Object;)Ljava/lang/Object;", false);
                }
            }
            case ExprAst.BinaryExpr bin -> emitBinaryExpr(mv, bin, ctx);
            case ExprAst.FieldAccessExpr fa -> {
                emitExpr(mv, fa.target(), ctx);
                mv.visitLdcInsn(fa.field());
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "getField",
                        "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
            }
            case ExprAst.CallExpr call -> {
                if (call.callee() instanceof ExprAst.IdentExpr id && "Some".equals(id.name()) && call.args().size() == 1) {
                    emitExpr(mv, call.args().get(0), ctx);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, OPT_INT, "some", "(Ljava/lang/Object;)" + OPT_DESC, true);
                } else if (call.callee() instanceof ExprAst.FieldAccessExpr fa
                        && fa.target() instanceof ExprAst.IdentExpr portId
                        && !ctx.locals.containsKey(portId.name())) {
                    // Inline infallible port call inside emitExpr / handler (e.g. Http.reply / Http.fail / Http.empty)
                    EvidenceCallSpec inlineEv = new EvidenceCallSpec(
                            portId.name(), fa.field(), true, null, null, call.args(), Map.of(), true);
                    emitPortCallInvoke(mv, inlineEv, List.of(), ctx);
                } else {
                    throw new IllegalStateException("Unsupported call expression in codegen: " + call);
                }
            }
            case ExprAst.LambdaExpr ignored -> mv.visitInsn(Opcodes.ACONST_NULL);
        }
    }

    private static void emitMatchExpr(MethodVisitor mv, ExprAst.MatchExpr m, EmitCtx ctx) {
        int scrutSlot = ctx.allocTemp();
        emitExpr(mv, m.scrutinee(), ctx);
        mv.visitVarInsn(Opcodes.ASTORE, scrutSlot);

        int resSlot = ctx.allocTemp();
        Label endMatch = new Label();
        List<ExprAst.MatchArmAst> arms = m.arms();

        for (int i = 0; i < arms.size(); i++) {
            ExprAst.MatchArmAst arm = arms.get(i);
            boolean isLast = (i == arms.size() - 1);
            Label nextArm = new Label();
            Map<String, Integer> savedLocals = new HashMap<>(ctx.locals);

            switch (arm.pattern()) {
                case PatternAst.WildcardPat ignored -> {
                }
                case PatternAst.LiteralPat lp -> {
                    if (!isLast) {
                        mv.visitVarInsn(Opcodes.ALOAD, scrutSlot);
                        emitLiteral(mv, lp.literal());
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "eq",
                                "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                        mv.visitJumpInsn(Opcodes.IFEQ, nextArm);
                    }
                }
                case PatternAst.VariantPat vp -> {
                    if (!isLast) {
                        mv.visitVarInsn(Opcodes.ALOAD, scrutSlot);
                        mv.visitLdcInsn(vp.name());
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "matchesVariant",
                                "(Ljava/lang/Object;Ljava/lang/String;)Z", false);
                        mv.visitJumpInsn(Opcodes.IFEQ, nextArm);
                    }
                    for (int bIdx = 0; bIdx < vp.bindings().size(); bIdx++) {
                        String bName = vp.bindings().get(bIdx);
                        if (!"_".equals(bName)) {
                            int bSlot = ctx.allocLocal(bName);
                            mv.visitVarInsn(Opcodes.ALOAD, scrutSlot);
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            pushInt(mv, bIdx);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "extractVariantBinding",
                                    "(Ljava/lang/Object;Ljava/lang/String;I)Ljava/lang/Object;", false);
                            mv.visitVarInsn(Opcodes.ASTORE, bSlot);
                        }
                    }
                }
            }

            emitExpr(mv, arm.body(), ctx);
            mv.visitVarInsn(Opcodes.ASTORE, resSlot);
            ctx.locals.clear();
            ctx.locals.putAll(savedLocals);

            if (!isLast) {
                mv.visitJumpInsn(Opcodes.GOTO, endMatch);
                mv.visitLabel(nextArm);
            }
        }
        mv.visitLabel(endMatch);
        mv.visitVarInsn(Opcodes.ALOAD, resSlot);
    }

    private static void emitBinaryExpr(MethodVisitor mv, ExprAst.BinaryExpr bin, EmitCtx ctx) {
        if ("&&".equals(bin.op())) {
            Label falseLbl = new Label();
            Label endLbl = new Label();
            emitExpr(mv, bin.left(), ctx);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, falseLbl);
            emitExpr(mv, bin.right(), ctx);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, falseLbl);
            mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;");
            mv.visitJumpInsn(Opcodes.GOTO, endLbl);
            mv.visitLabel(falseLbl);
            mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;");
            mv.visitLabel(endLbl);
            return;
        }
        if ("||".equals(bin.op())) {
            Label trueLbl = new Label();
            Label endLbl = new Label();
            emitExpr(mv, bin.left(), ctx);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
            mv.visitJumpInsn(Opcodes.IFNE, trueLbl);
            emitExpr(mv, bin.right(), ctx);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, VALUES_INT, "asBool", "(Ljava/lang/Object;)Z", false);
            mv.visitJumpInsn(Opcodes.IFNE, trueLbl);
            mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;");
            mv.visitJumpInsn(Opcodes.GOTO, endLbl);
            mv.visitLabel(trueLbl);
            mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;");
            mv.visitLabel(endLbl);
            return;
        }

        switch (bin.op()) {
            case "+", "-", "*", "/", "%" -> {
                emitExpr(mv, bin.left(), ctx);
                emitExpr(mv, bin.right(), ctx);
                String helper = switch (bin.op()) {
                    case "+" -> "add";
                    case "-" -> "sub";
                    case "*" -> "mul";
                    case "/" -> "div";
                    default -> "mod";
                };
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, helper,
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
            }
            default -> {
                mv.visitLdcInsn(bin.op());
                emitExpr(mv, bin.left(), ctx);
                emitExpr(mv, bin.right(), ctx);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.rtInternal, "cmp",
                        "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Boolean;", false);
            }
        }
    }

    private static byte[] emitMainClass(
            String mainInternal,
            String rtInternal,
            String schemasInternal,
            LirModule lir,
            Map<String, String> artifactInternals,
            Map<String, HirType.RecordType> schemaRegistry,
            Set<String> generatedInternals
    ) {
        ClassWriter cw = createWriter(generatedInternals);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                mainInternal, null, OBJ, null);
        cw.visitSource("Main.ros", null);

        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "DDL_SQL", STR_DESC, null, lir.ddlSql()).visitEnd();

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, OBJ, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        // public static Map<String, ArtifactInvoker> artifacts()
        MethodVisitor artsMv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "artifacts",
                "()Ljava/util/Map;",
                null,
                null
        );
        artsMv.visitCode();
        artsMv.visitTypeInsn(Opcodes.NEW, "java/util/LinkedHashMap");
        artsMv.visitInsn(Opcodes.DUP);
        artsMv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/LinkedHashMap", "<init>", "()V", false);
        artsMv.visitVarInsn(Opcodes.ASTORE, 0);
        for (Map.Entry<String, String> entry : artifactInternals.entrySet()) {
            artsMv.visitVarInsn(Opcodes.ALOAD, 0);
            artsMv.visitLdcInsn(entry.getKey());
            artsMv.visitFieldInsn(Opcodes.GETSTATIC, entry.getValue(), "INSTANCE", INVOKER_DESC);
            artsMv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
            artsMv.visitInsn(Opcodes.POP);
        }
        artsMv.visitVarInsn(Opcodes.ALOAD, 0);
        artsMv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Collections", "unmodifiableMap",
                "(Ljava/util/Map;)Ljava/util/Map;", false);
        artsMv.visitInsn(Opcodes.ARETURN);
        artsMv.visitMaxs(0, 0);
        artsMv.visitEnd();

        List<String> extNames = new ArrayList<>();
        List<String> extCoords = new ArrayList<>();
        lir.hir().ports().values().forEach(p -> {
            if (!p.builtin()) {
                extNames.add(p.name());
                extCoords.add(p.foreignCoordinate() == null ? "ext:" + p.name() : p.foreignCoordinate());
            }
        });

        String fixedClock = extractTopologyClockArg(lir.topologies());
        long seqSeed = extractTopologySeqUuidArg(lir.topologies());
        List<String> tableSchemaFields = new ArrayList<>();
        schemaRegistry.forEach((k, rec) -> {
            if (rec.tableName() != null) {
                tableSchemaFields.add(k);
            }
        });

        // public static EvidenceVector createTestPurePorts()
        MethodVisitor testPortsMv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "createTestPurePorts",
                "()" + EV_DESC,
                null,
                null
        );
        testPortsMv.visitCode();
        testPortsMv.visitLdcInsn(fixedClock);
        testPortsMv.visitLdcInsn(seqSeed);
        pushInt(testPortsMv, tableSchemaFields.size());
        testPortsMv.visitTypeInsn(Opcodes.ANEWARRAY, SCHEMA_INT);
        for (int i = 0; i < tableSchemaFields.size(); i++) {
            testPortsMv.visitInsn(Opcodes.DUP);
            pushInt(testPortsMv, i);
            testPortsMv.visitFieldInsn(Opcodes.GETSTATIC, schemasInternal, tableSchemaFields.get(i), SCHEMA_DESC);
            testPortsMv.visitInsn(Opcodes.AASTORE);
        }
        pushStringArray(testPortsMv, extNames);
        pushStringArray(testPortsMv, extCoords);
        testPortsMv.visitMethodInsn(Opcodes.INVOKESTATIC, rtInternal, "createTestPurePorts",
                "(Ljava/lang/String;J[" + SCHEMA_DESC + "[Ljava/lang/String;[Ljava/lang/String;)" + EV_DESC, false);
        testPortsMv.visitInsn(Opcodes.ARETURN);
        testPortsMv.visitMaxs(0, 0);
        testPortsMv.visitEnd();

        // public static EvidenceVector createProdPorts()
        MethodVisitor prodPortsMv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "createProdPorts",
                "()" + EV_DESC,
                null,
                null
        );
        prodPortsMv.visitCode();
        prodPortsMv.visitLdcInsn(lir.ddlSql());
        pushStringArray(prodPortsMv, extNames);
        pushStringArray(prodPortsMv, extCoords);
        prodPortsMv.visitMethodInsn(Opcodes.INVOKESTATIC, rtInternal, "createProdPorts",
                "(Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)" + EV_DESC, false);
        prodPortsMv.visitInsn(Opcodes.ARETURN);
        prodPortsMv.visitMaxs(0, 0);
        prodPortsMv.visitEnd();

        // public static LoomHttpServer buildServer(int port, EvidenceVector ports)
        String serverInt = "dev/rosetta/runtime/port/http/LoomHttpServer";
        String serverBuilderInt = "dev/rosetta/runtime/port/http/LoomHttpServer$Builder";
        MethodVisitor srvMv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "buildServer",
                "(I" + EV_DESC + ")L" + serverInt + ";",
                null,
                null
        );
        srvMv.visitCode();
        srvMv.visitVarInsn(Opcodes.ALOAD, 1);
        srvMv.visitMethodInsn(Opcodes.INVOKESTATIC, serverInt, "builder",
                "(" + EV_DESC + ")L" + serverBuilderInt + ";", false);
        srvMv.visitVarInsn(Opcodes.ILOAD, 0);
        srvMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, serverBuilderInt, "port",
                "(I)L" + serverBuilderInt + ";", false);
        srvMv.visitLdcInsn(org.objectweb.asm.Type.getObjectType(mainInternal));
        srvMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader",
                "()Ljava/lang/ClassLoader;", false);
        srvMv.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/rosetta/runtime/diag/DagIndex", "fromResource",
                "(Ljava/lang/ClassLoader;)Ldev/rosetta/runtime/diag/DagIndex;", false);
        srvMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, serverBuilderInt, "dagIndex",
                "(Ldev/rosetta/runtime/diag/DagIndex;)L" + serverBuilderInt + ";", false);

        for (MirArtifact art : lir.artifacts()) {
            if (art.ast().trigger() instanceof TriggerAst.HttpTrigger http) {
                String artInt = artifactInternals.get(art.ast().qualifiedName());
                srvMv.visitLdcInsn(http.method());
                srvMv.visitLdcInsn(http.pathPattern());
                srvMv.visitLdcInsn(art.ast().qualifiedName());
                srvMv.visitLdcInsn(art.artifactHash());
                srvMv.visitFieldInsn(Opcodes.GETSTATIC, artInt, "INSTANCE", INVOKER_DESC);
                srvMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, serverBuilderInt, "route",
                        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;" + INVOKER_DESC + ")L" + serverBuilderInt + ";", false);
            }
        }
        srvMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, serverBuilderInt, "build", "()L" + serverInt + ";", false);
        srvMv.visitInsn(Opcodes.ARETURN);
        srvMv.visitMaxs(0, 0);
        srvMv.visitEnd();

        // public static void main(String[] args)
        MethodVisitor mainMv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "main",
                "([Ljava/lang/String;)V",
                null,
                null
        );
        mainMv.visitCode();
        Label normalStart = new Label();
        Label verifyMode = new Label();

        mainMv.visitVarInsn(Opcodes.ALOAD, 0);
        mainMv.visitJumpInsn(Opcodes.IFNULL, normalStart);
        mainMv.visitInsn(Opcodes.ICONST_0);
        mainMv.visitVarInsn(Opcodes.ISTORE, 1);
        Label loopStart = new Label();
        mainMv.visitLabel(loopStart);
        mainMv.visitVarInsn(Opcodes.ILOAD, 1);
        mainMv.visitVarInsn(Opcodes.ALOAD, 0);
        mainMv.visitInsn(Opcodes.ARRAYLENGTH);
        mainMv.visitJumpInsn(Opcodes.IF_ICMPGE, normalStart);
        mainMv.visitLdcInsn("--verify");
        mainMv.visitVarInsn(Opcodes.ALOAD, 0);
        mainMv.visitVarInsn(Opcodes.ILOAD, 1);
        mainMv.visitInsn(Opcodes.AALOAD);
        mainMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false);
        mainMv.visitJumpInsn(Opcodes.IFNE, verifyMode);
        mainMv.visitIincInsn(1, 1);
        mainMv.visitJumpInsn(Opcodes.GOTO, loopStart);

        // --verify branch: force verification/initialization of $Schemas, DagIndex, TestPure ports, and all ArtifactInvokers
        mainMv.visitLabel(verifyMode);
        mainMv.visitMethodInsn(Opcodes.INVOKESTATIC, mainInternal, "createTestPurePorts", "()" + EV_DESC, false);
        mainMv.visitInsn(Opcodes.POP);
        mainMv.visitLdcInsn(org.objectweb.asm.Type.getObjectType(mainInternal));
        mainMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader",
                "()Ljava/lang/ClassLoader;", false);
        mainMv.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/rosetta/runtime/diag/DagIndex", "fromResource",
                "(Ljava/lang/ClassLoader;)Ldev/rosetta/runtime/diag/DagIndex;", false);
        mainMv.visitInsn(Opcodes.POP);
        mainMv.visitMethodInsn(Opcodes.INVOKESTATIC, mainInternal, "artifacts", "()Ljava/util/Map;", false);
        mainMv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "size", "()I", true);
        mainMv.visitVarInsn(Opcodes.ISTORE, 2);
        mainMv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mainMv.visitLdcInsn("ROSETTA_VERIFY_OK:" + lir.moduleName());
        mainMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println", "(Ljava/lang/String;)V", false);
        mainMv.visitInsn(Opcodes.RETURN);

        // Normal server startup branch
        mainMv.visitLabel(normalStart);
        mainMv.visitMethodInsn(Opcodes.INVOKESTATIC, serverInt, "resolvePortFromEnv", "()I", false);
        mainMv.visitMethodInsn(Opcodes.INVOKESTATIC, mainInternal, "createProdPorts", "()" + EV_DESC, false);
        mainMv.visitMethodInsn(Opcodes.INVOKESTATIC, mainInternal, "buildServer",
                "(I" + EV_DESC + ")L" + serverInt + ";", false);
        mainMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, serverInt, "start", "()L" + serverInt + ";", false);
        mainMv.visitInsn(Opcodes.POP);
        mainMv.visitInsn(Opcodes.RETURN);
        mainMv.visitMaxs(0, 0);
        mainMv.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static String extractTopologyClockArg(List<TopologyDeclAst> topos) {
        for (TopologyDeclAst t : topos) {
            if ("TestPure".equals(t.name())) {
                for (TopologyStmtAst s : t.statements()) {
                    if (s instanceof TopologyStmtAst.BindStmt b
                            && "Clock".equals(b.portName())
                            && b.provider() instanceof ExprAst.CallExpr c
                            && !c.args().isEmpty()
                            && c.args().get(0) instanceof ExprAst.LiteralExpr(LiteralAst.StrLit(String iso))) {
                        return iso;
                    }
                }
            }
        }
        return "2026-01-01T00:00:00Z";
    }

    private static long extractTopologySeqUuidArg(List<TopologyDeclAst> topos) {
        for (TopologyDeclAst t : topos) {
            if ("TestPure".equals(t.name())) {
                for (TopologyStmtAst s : t.statements()) {
                    if (s instanceof TopologyStmtAst.BindStmt b
                            && "Id".equals(b.portName())
                            && b.provider() instanceof ExprAst.CallExpr c
                            && !c.args().isEmpty()
                            && c.args().get(0) instanceof ExprAst.LiteralExpr(LiteralAst.IntLit il)) {
                        return il.value();
                    }
                }
            }
        }
        return 1L;
    }

    private static void emitObjectArray(MethodVisitor mv, List<ExprAst> exprs, EmitCtx ctx) {
        pushInt(mv, exprs.size());
        mv.visitTypeInsn(Opcodes.ANEWARRAY, OBJ);
        for (int i = 0; i < exprs.size(); i++) {
            mv.visitInsn(Opcodes.DUP);
            pushInt(mv, i);
            emitExpr(mv, exprs.get(i), ctx);
            mv.visitInsn(Opcodes.AASTORE);
        }
    }

    private static void emitLiteral(MethodVisitor mv, LiteralAst lit) {
        switch (lit) {
            case LiteralAst.BoolLit b -> mv.visitFieldInsn(
                    Opcodes.GETSTATIC, "java/lang/Boolean", b.value() ? "TRUE" : "FALSE", "Ljava/lang/Boolean;");
            case LiteralAst.IntLit i -> {
                if (i.value() >= Integer.MIN_VALUE && i.value() <= Integer.MAX_VALUE) {
                    pushBoxedInt(mv, (int) i.value());
                } else {
                    pushBoxedLong(mv, i.value());
                }
            }
            case LiteralAst.DecLit d -> pushBigDecimal(mv, d.value());
            case LiteralAst.StrLit s -> mv.visitLdcInsn(s.value());
        }
    }

    private static void pushBoxedConstant(MethodVisitor mv, Object val) {
        if (val instanceof Boolean b) {
            mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", b ? "TRUE" : "FALSE", "Ljava/lang/Boolean;");
        } else if (val instanceof Integer i) {
            pushBoxedInt(mv, i);
        } else if (val instanceof Long l) {
            pushBoxedLong(mv, l);
        } else if (val instanceof BigDecimal bd) {
            pushBigDecimal(mv, bd);
        } else {
            mv.visitLdcInsn(String.valueOf(val));
        }
    }

    private static void pushBool(MethodVisitor mv, boolean v) {
        mv.visitInsn(v ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
    }

    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) {
            mv.visitInsn(Opcodes.ICONST_0 + v);
        } else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.BIPUSH, v);
        } else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.SIPUSH, v);
        } else {
            mv.visitLdcInsn(v);
        }
    }

    private static void pushBoxedInt(MethodVisitor mv, int v) {
        pushInt(mv, v);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
    }

    private static void pushBoxedLong(MethodVisitor mv, long v) {
        mv.visitLdcInsn(v);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
    }

    private static void pushBigDecimal(MethodVisitor mv, BigDecimal bd) {
        mv.visitTypeInsn(Opcodes.NEW, "java/math/BigDecimal");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(bd.toPlainString());
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/math/BigDecimal", "<init>", "(Ljava/lang/String;)V", false);
    }

    private static void pushStringList(MethodVisitor mv, List<String> items) {
        pushStringArray(mv, items);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/List", "of",
                "([Ljava/lang/Object;)Ljava/util/List;", true);
    }

    private static void pushStringArray(MethodVisitor mv, List<String> items) {
        pushInt(mv, items.size());
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        for (int i = 0; i < items.size(); i++) {
            mv.visitInsn(Opcodes.DUP);
            pushInt(mv, i);
            mv.visitLdcInsn(items.get(i));
            mv.visitInsn(Opcodes.AASTORE);
        }
    }

    private static boolean hasVariantArm(List<ErrorArmAst> arms, String variant) {
        for (ErrorArmAst arm : arms) {
            if (arm.pattern() instanceof PatternAst.VariantPat vp && vp.name().equals(variant)) {
                return true;
            }
        }
        return false;
    }

    public static String sanitizeIdent(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.toString();
    }

    private static ClassWriter createWriter(Set<String> generatedInternals) {
        ClassLoader cl = AsmClassfileBackend.class.getClassLoader();
        return new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                if (type1.equals(type2)) {
                    return type1;
                }
                if (OBJ.equals(type1) || OBJ.equals(type2)) {
                    return OBJ;
                }
                if (generatedInternals.contains(type1) || generatedInternals.contains(type2)) {
                    return OBJ;
                }
                try {
                    Class<?> c1 = Class.forName(type1.replace('/', '.'), false, cl);
                    Class<?> c2 = Class.forName(type2.replace('/', '.'), false, cl);
                    if (c1.isAssignableFrom(c2)) {
                        return type1;
                    }
                    if (c2.isAssignableFrom(c1)) {
                        return type2;
                    }
                    if (c1.isInterface() || c2.isInterface()) {
                        return OBJ;
                    }
                    do {
                        c1 = c1.getSuperclass();
                    } while (!c1.isAssignableFrom(c2));
                    return c1.getName().replace('.', '/');
                } catch (ClassNotFoundException ex) {
                    return OBJ;
                }
            }
        };
    }

    private static final class EmitCtx {
        final String rtInternal;
        final String schemasInternal;
        final Map<String, HirType.RecordType> schemaRegistry;
        final Set<String> enumConstants;
        final Map<String, Integer> locals = new HashMap<>();
        final List<Integer> activeTxSlots = new ArrayList<>();
        int nextSlot;

        EmitCtx(
                String rtInternal,
                String schemasInternal,
                Map<String, HirType.RecordType> schemaRegistry,
                Set<String> enumConstants,
                int firstFreeSlot
        ) {
            this.rtInternal = rtInternal;
            this.schemasInternal = schemasInternal;
            this.schemaRegistry = schemaRegistry;
            this.enumConstants = enumConstants;
            this.nextSlot = firstFreeSlot;
        }

        int allocLocal(String name) {
            int s = nextSlot++;
            locals.put(name, s);
            return s;
        }

        int allocTemp() {
            return nextSlot++;
        }
    }
}
