package dev.rosetta.compiler.ast;

import java.util.List;
import java.util.Objects;

public final class DeclAst {

    private DeclAst() {
    }

    public record AnnotationAst(String name, String arg, SourceSpan span) {
        public AnnotationAst {
            Objects.requireNonNull(name, "name");
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record FieldDeclAst(
            List<AnnotationAst> annotations,
            String name,
            TypeSpecAst type,
            LiteralAst defaultValue,
            SourceSpan span
    ) {
        public FieldDeclAst {
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record ParamDeclAst(List<AnnotationAst> annotations, String name, TypeSpecAst type) {
        public ParamDeclAst {
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }
    }

    public record VariantDeclAst(String name, List<FieldDeclAst> fields) {
        public VariantDeclAst {
            Objects.requireNonNull(name, "name");
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    public record SchemaDeclAst(
            List<AnnotationAst> annotations,
            String name,
            boolean aliasForm,
            TypeSpecAst aliasType,
            List<FieldDeclAst> blockFields,
            SourceSpan span
    ) {
        public SchemaDeclAst {
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
            Objects.requireNonNull(name, "name");
            blockFields = blockFields == null ? List.of() : List.copyOf(blockFields);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record PortOpAst(
            String name,
            List<String> typeParams,
            List<ParamDeclAst> params,
            TypeSpecAst returnType,
            List<VariantDeclAst> errorVariants,
            SourceSpan span
    ) {
        public PortOpAst {
            Objects.requireNonNull(name, "name");
            typeParams = typeParams == null ? List.of() : List.copyOf(typeParams);
            params = params == null ? List.of() : List.copyOf(params);
            Objects.requireNonNull(returnType, "returnType");
            errorVariants = errorVariants == null ? List.of() : List.copyOf(errorVariants);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record PortDeclAst(
            List<AnnotationAst> annotations,
            String name,
            String fromCoord,
            List<PortOpAst> ops,
            SourceSpan span
    ) {
        public PortDeclAst {
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
            Objects.requireNonNull(name, "name");
            ops = ops == null ? List.of() : List.copyOf(ops);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record PolicyRefAst(
            String policyName,
            List<ExprAst> args,
            SourceSpan span
    ) {
        public PolicyRefAst {
            Objects.requireNonNull(policyName, "policyName");
            args = args == null ? List.of() : List.copyOf(args);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record PolicyDeclAst(
            List<AnnotationAst> annotations,
            String name,
            List<ParamDeclAst> params,
            List<ErrorArmAst> arms,
            SourceSpan span
    ) {
        public PolicyDeclAst {
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
            Objects.requireNonNull(name, "name");
            params = params == null ? List.of() : List.copyOf(params);
            arms = arms == null ? List.of() : List.copyOf(arms);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public sealed interface TriggerAst permits TriggerAst.HttpTrigger, TriggerAst.CallTrigger {
        record HttpTrigger(String method, String pathPattern) implements TriggerAst {
            public HttpTrigger {
                Objects.requireNonNull(method, "method");
                Objects.requireNonNull(pathPattern, "pathPattern");
            }
        }

        record CallTrigger(List<ParamDeclAst> params) implements TriggerAst {
            public CallTrigger {
                params = params == null ? List.of() : List.copyOf(params);
            }
        }
    }

    public record OracleAst(String kind, ExprAst expr, SourceSpan span) {
        public OracleAst {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(expr, "expr");
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public sealed interface NodeRhsAst permits NodeRhsAst.ExprRhs, NodeRhsAst.GuardRhs {
        record ExprRhs(ExprAst expr) implements NodeRhsAst {
            public ExprRhs {
                Objects.requireNonNull(expr, "expr");
            }
        }

        record GuardRhs(ExprAst condition, String elseError) implements NodeRhsAst {
            public GuardRhs {
                Objects.requireNonNull(condition, "condition");
                Objects.requireNonNull(elseError, "elseError");
            }
        }
    }

    public record ErrorArmAst(PatternAst pattern, ExprAst handler, SourceSpan span) {
        public ErrorArmAst {
            Objects.requireNonNull(pattern, "pattern");
            Objects.requireNonNull(handler, "handler");
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }

    public record NodeDeclAst(
            String id,
            NodeRhsAst rhs,
            List<ErrorArmAst> errorArms,
            List<PolicyRefAst> policyRefs,
            SourceSpan span
    ) {
        public NodeDeclAst {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(rhs, "rhs");
            errorArms = errorArms == null ? List.of() : List.copyOf(errorArms);
            policyRefs = policyRefs == null ? List.of() : List.copyOf(policyRefs);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }

        public NodeDeclAst(String id, NodeRhsAst rhs, List<ErrorArmAst> errorArms, SourceSpan span) {
            this(id, rhs, errorArms, List.of(), span);
        }
    }

    public record ArtifactDeclAst(
            List<AnnotationAst> annotations,
            String qualifiedName,
            List<String> capabilities,
            TypeSpecAst returnType,
            TriggerAst trigger,
            List<PolicyRefAst> usedPolicies,
            List<OracleAst> oracles,
            List<NodeDeclAst> nodes,
            ExprAst emitExpr,
            SourceSpan span
    ) {
        public ArtifactDeclAst {
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
            Objects.requireNonNull(qualifiedName, "qualifiedName");
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
            Objects.requireNonNull(returnType, "returnType");
            usedPolicies = usedPolicies == null ? List.of() : List.copyOf(usedPolicies);
            oracles = oracles == null ? List.of() : List.copyOf(oracles);
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            Objects.requireNonNull(emitExpr, "emitExpr");
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }

        public ArtifactDeclAst(
                List<AnnotationAst> annotations,
                String qualifiedName,
                List<String> capabilities,
                TypeSpecAst returnType,
                TriggerAst trigger,
                List<OracleAst> oracles,
                List<NodeDeclAst> nodes,
                ExprAst emitExpr,
                SourceSpan span
        ) {
            this(annotations, qualifiedName, capabilities, returnType, trigger, List.of(), oracles, nodes, emitExpr, span);
        }
    }

    public sealed interface TopologyStmtAst permits
            TopologyStmtAst.TargetStmt,
            TopologyStmtAst.ServeStmt,
            TopologyStmtAst.BindStmt {

        record TargetStmt(String target) implements TopologyStmtAst {
            public TargetStmt {
                Objects.requireNonNull(target, "target");
            }
        }

        record ServeStmt(List<String> artifacts, boolean wildcard) implements TopologyStmtAst {
            public ServeStmt {
                artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
            }

            public ServeStmt(List<String> artifacts) {
                this(artifacts, false);
            }

            public static ServeStmt wildcardAll() {
                return new ServeStmt(List.of(), true);
            }
        }

        record BindStmt(String portName, ExprAst provider) implements TopologyStmtAst {
            public BindStmt {
                Objects.requireNonNull(portName, "portName");
                Objects.requireNonNull(provider, "provider");
            }
        }
    }

    public record TopologyDeclAst(String name, List<TopologyStmtAst> statements, SourceSpan span) {
        public TopologyDeclAst {
            Objects.requireNonNull(name, "name");
            statements = statements == null ? List.of() : List.copyOf(statements);
            span = span == null ? SourceSpan.SYNTHETIC : span;
        }
    }
}
