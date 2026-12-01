package dev.rosetta.compiler.backend.jvm;

import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Post-emit ASM bytecode capability confinement & isolation verifier.
 * Rejects any {@code Artifact} classfile referencing ambient OS/I/O/reflection/JDBC/process APIs,
 * carrier-thread pinning monitors ({@code synchronized}), or leaking {@code dev/rosetta/compiler/*}
 * types into runtime bytecode.
 */
public final class CapabilityBytecodeVerifier {

    private static final Set<String> FORBIDDEN_EXACT_OWNERS = Set.of(
            "java/io/File",
            "java/io/FileInputStream",
            "java/io/FileOutputStream",
            "java/io/RandomAccessFile",
            "java/nio/file/Files",
            "java/nio/file/Paths",
            "java/nio/file/Path",
            "java/nio/file/FileSystems",
            "java/nio/channels/FileChannel",
            "java/lang/Runtime",
            "java/lang/ProcessBuilder",
            "java/lang/ClassLoader",
            "java/lang/Thread",
            "java/lang/invoke/MethodHandles",
            "java/lang/invoke/MethodHandles$Lookup",
            "java/sql/DriverManager",
            "java/net/Socket",
            "java/net/ServerSocket",
            "java/net/URL",
            "dev/rosetta/runtime/port/db/JdbcDbPort",
            "dev/rosetta/runtime/port/fs/NioFsPort"
    );

    private static final List<String> FORBIDDEN_OWNER_PREFIXES = List.of(
            "java/lang/reflect/",
            "java/net/http/",
            "dev/rosetta/compiler/"
    );

    public record Violation(String className, String member, String target) {
    }

    private CapabilityBytecodeVerifier() {
    }

    public static void verifyArtifactClasses(List<byte[]> artifactClassBytes) {
        for (byte[] bytes : artifactClassBytes) {
            verifyClass(bytes);
        }
    }

    public static void verifyClass(byte[] classBytes) {
        List<Violation> violations = inspect(classBytes);
        if (!violations.isEmpty()) {
            Violation v = violations.get(0);
            throw new RosettaCompileException(
                    CompilerDiagnostics.capabilityDenied(
                            v.className(),
                            v.member(),
                            v.target(),
                            "bytecode_verify",
                            List.of(),
                            java.util.Map.of()
                    )
            );
        }
    }

    public static List<Violation> inspect(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        ClassNode cn = new ClassNode(Opcodes.ASM9);
        reader.accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        List<Violation> violations = new ArrayList<>();
        if (cn.version != Opcodes.V21) {
            violations.add(new Violation(cn.name, "<header>", "classfile_version:" + cn.version));
        }

        for (FieldNode fn : cn.fields) {
            checkDescriptor(cn.name, fn.name, fn.desc, violations);
        }

        for (MethodNode mn : cn.methods) {
            if ((mn.access & Opcodes.ACC_SYNCHRONIZED) != 0) {
                violations.add(new Violation(cn.name, mn.name, "ACC_SYNCHRONIZED"));
            }
            checkDescriptor(cn.name, mn.name, mn.desc, violations);
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == Opcodes.MONITORENTER || insn.getOpcode() == Opcodes.MONITOREXIT) {
                    violations.add(new Violation(cn.name, mn.name, "MONITOR_PINNING"));
                } else if (insn instanceof MethodInsnNode min) {
                    if (isForbiddenOwner(min.owner) || isForbiddenRestrictedCall(min.owner, min.name)) {
                        violations.add(new Violation(cn.name, mn.name, min.owner + "." + min.name));
                    }
                    checkDescriptor(cn.name, mn.name, min.desc, violations);
                } else if (insn instanceof FieldInsnNode fin) {
                    if (isForbiddenOwner(fin.owner)) {
                        violations.add(new Violation(cn.name, mn.name, fin.owner + "." + fin.name));
                    }
                    checkDescriptor(cn.name, mn.name, fin.desc, violations);
                } else if (insn instanceof TypeInsnNode tin) {
                    if (isForbiddenOwner(tin.desc)) {
                        violations.add(new Violation(cn.name, mn.name, tin.desc));
                    }
                } else if (insn instanceof LdcInsnNode ldc) {
                    checkConstantArg(cn.name, mn.name, ldc.cst, violations);
                } else if (insn instanceof InvokeDynamicInsnNode indy) {
                    if (isForbiddenOwner(indy.bsm.getOwner())
                            || isForbiddenRestrictedCall(indy.bsm.getOwner(), indy.bsm.getName())) {
                        violations.add(new Violation(cn.name, mn.name, indy.bsm.getOwner() + "." + indy.bsm.getName()));
                    }
                    checkDescriptor(cn.name, mn.name, indy.desc, violations);
                    if (indy.bsmArgs != null) {
                        for (Object arg : indy.bsmArgs) {
                            checkConstantArg(cn.name, mn.name, arg, violations);
                        }
                    }
                }
            }
        }
        return violations;
    }

    private static void checkConstantArg(String className, String member, Object arg, List<Violation> violations) {
        if (arg instanceof Handle h) {
            if (isForbiddenOwner(h.getOwner()) || isForbiddenRestrictedCall(h.getOwner(), h.getName())) {
                violations.add(new Violation(className, member, h.getOwner() + "." + h.getName()));
            }
            checkDescriptor(className, member, h.getDesc(), violations);
        } else if (arg instanceof Type t) {
            if (t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY) {
                if (isForbiddenOwner(t.getInternalName())) {
                    violations.add(new Violation(className, member, t.getInternalName()));
                }
            } else if (t.getSort() == Type.METHOD) {
                checkDescriptor(className, member, t.getDescriptor(), violations);
            }
        } else if (arg instanceof ConstantDynamic cd) {
            checkConstantArg(className, member, cd.getBootstrapMethod(), violations);
            checkDescriptor(className, member, cd.getDescriptor(), violations);
            for (int i = 0; i < cd.getBootstrapMethodArgumentCount(); i++) {
                checkConstantArg(className, member, cd.getBootstrapMethodArgument(i), violations);
            }
        }
    }

    private static boolean isForbiddenOwner(String internalName) {
        if (internalName == null) {
            return false;
        }
        String clean = internalName;
        while (clean.startsWith("[")) {
            clean = clean.substring(1);
        }
        if (clean.startsWith("L") && clean.endsWith(";")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        if (FORBIDDEN_EXACT_OWNERS.contains(clean)) {
            return true;
        }
        for (String prefix : FORBIDDEN_OWNER_PREFIXES) {
            if (clean.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isForbiddenRestrictedCall(String owner, String methodName) {
        if ("java/lang/System".equals(owner)) {
            return "exit".equals(methodName)
                    || "getenv".equals(methodName)
                    || "getProperty".equals(methodName)
                    || "getProperties".equals(methodName)
                    || "setProperty".equals(methodName)
                    || "load".equals(methodName)
                    || "loadLibrary".equals(methodName);
        }
        if ("java/lang/Class".equals(owner)) {
            return "forName".equals(methodName)
                    || "getDeclaredMethod".equals(methodName)
                    || "getMethod".equals(methodName)
                    || "getDeclaredField".equals(methodName)
                    || "getField".equals(methodName)
                    || "getDeclaredConstructor".equals(methodName)
                    || "getConstructor".equals(methodName);
        }
        return false;
    }

    private static void checkDescriptor(String className, String member, String desc, List<Violation> violations) {
        if (desc == null) {
            return;
        }
        for (String prefix : FORBIDDEN_OWNER_PREFIXES) {
            if (desc.contains("L" + prefix)) {
                violations.add(new Violation(className, member, desc));
            }
        }
        for (String forbidden : FORBIDDEN_EXACT_OWNERS) {
            if (desc.contains("L" + forbidden + ";")) {
                violations.add(new Violation(className, member, forbidden));
            }
        }
    }
}
