package dev.rosetta.compiler.ast;

import java.util.List;
import java.util.Objects;

public sealed interface TypeSpecAst permits
        TypeSpecAst.PrimType,
        TypeSpecAst.ContainerType,
        TypeSpecAst.PickType,
        TypeSpecAst.OmitType,
        TypeSpecAst.ExtendType,
        TypeSpecAst.EnumType,
        TypeSpecAst.UnionType,
        TypeSpecAst.InlineRecordType,
        TypeSpecAst.RefType {

    sealed interface ConstraintAst permits
            ConstraintAst.CmpConstraint,
            ConstraintAst.RangeConstraint,
            ConstraintAst.RegexConstraint {

        record CmpConstraint(String op, String numberRaw) implements ConstraintAst {
            public CmpConstraint {
                Objects.requireNonNull(op, "op");
                Objects.requireNonNull(numberRaw, "numberRaw");
            }
        }

        record RangeConstraint(String minRaw, String maxRaw) implements ConstraintAst {
            public RangeConstraint {
                Objects.requireNonNull(minRaw, "minRaw");
                Objects.requireNonNull(maxRaw, "maxRaw");
            }
        }

        record RegexConstraint(String pattern) implements ConstraintAst {
            public RegexConstraint {
                Objects.requireNonNull(pattern, "pattern");
            }
        }
    }

    record PrimType(String name, List<ConstraintAst> constraints) implements TypeSpecAst {
        public PrimType {
            Objects.requireNonNull(name, "name");
            constraints = constraints == null ? List.of() : List.copyOf(constraints);
        }
    }

    record ContainerType(String kind, List<TypeSpecAst> args) implements TypeSpecAst {
        public ContainerType {
            Objects.requireNonNull(kind, "kind");
            args = args == null ? List.of() : List.copyOf(args);
        }
    }

    record PickType(String baseSchema, List<String> fields) implements TypeSpecAst {
        public PickType {
            Objects.requireNonNull(baseSchema, "baseSchema");
            fields = List.copyOf(fields);
        }
    }

    record OmitType(String baseSchema, List<String> fields) implements TypeSpecAst {
        public OmitType {
            Objects.requireNonNull(baseSchema, "baseSchema");
            fields = List.copyOf(fields);
        }
    }

    record ExtendType(TypeSpecAst baseType, List<DeclAst.FieldDeclAst> extraFields) implements TypeSpecAst {
        public ExtendType {
            Objects.requireNonNull(baseType, "baseType");
            extraFields = List.copyOf(extraFields);
        }
    }

    record EnumType(List<String> variants) implements TypeSpecAst {
        public EnumType {
            variants = List.copyOf(variants);
        }
    }

    record UnionType(List<DeclAst.VariantDeclAst> variants) implements TypeSpecAst {
        public UnionType {
            variants = List.copyOf(variants);
        }
    }

    record InlineRecordType(List<DeclAst.FieldDeclAst> fields) implements TypeSpecAst {
        public InlineRecordType {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    record RefType(String name, List<TypeSpecAst> typeArgs) implements TypeSpecAst {
        public RefType {
            Objects.requireNonNull(name, "name");
            typeArgs = typeArgs == null ? List.of() : List.copyOf(typeArgs);
        }
    }
}
