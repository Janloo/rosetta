package dev.rosetta.compiler.hir;

import dev.rosetta.runtime.core.Sensitivity;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Resolved target-agnostic High-Level IR (HIR) type algebra with refinements and GDPR sensitivity metadata.
 */
public sealed interface HirType permits
        HirType.PrimType,
        HirType.OptType,
        HirType.ListType,
        HirType.MapType,
        HirType.PageType,
        HirType.EnumType,
        HirType.UnionType,
        HirType.RecordType,
        HirType.FuncType,
        HirType.SpecialType,
        HirType.TypeVar {

    enum PrimKind {
        STR, INT, DEC, BOOL, UUID, TIME, DATE, BYTES, UNIT, ANY
    }

    record RefinementSpec(
            Integer minLen,
            Integer maxLen,
            String regex,
            Pattern compiledPattern,
            BigDecimal minDec,
            BigDecimal exclusiveMinDec,
            BigDecimal maxDec,
            BigDecimal exclusiveMaxDec,
            Long minInt,
            Long maxInt
    ) {
        public static final RefinementSpec NONE = new RefinementSpec(
                null, null, null, null, null, null, null, null, null, null);

        public boolean isEmpty() {
            return minLen == null && maxLen == null && regex == null
                    && minDec == null && exclusiveMinDec == null && maxDec == null && exclusiveMaxDec == null
                    && minInt == null && maxInt == null;
        }
    }

    record FieldSpec(
            String name,
            HirType type,
            Object defaultValue,
            Sensitivity sensitivity,
            boolean primaryKey,
            String uniqueConstraint,
            boolean internal
    ) {
        public FieldSpec {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
            sensitivity = sensitivity == null ? Sensitivity.NONE : sensitivity;
        }

        public FieldSpec(
                String name,
                HirType type,
                Object defaultValue,
                Sensitivity sensitivity,
                boolean primaryKey,
                String uniqueConstraint
        ) {
            this(name, type, defaultValue, sensitivity, primaryKey, uniqueConstraint, false);
        }

        public boolean isRequired() {
            return !(type instanceof OptType) && defaultValue == null;
        }
    }

    record VariantSpec(String name, List<FieldSpec> fields) {
        public VariantSpec {
            Objects.requireNonNull(name, "name");
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    record PrimType(PrimKind kind, RefinementSpec refinement) implements HirType {
        public PrimType {
            Objects.requireNonNull(kind, "kind");
            refinement = refinement == null ? RefinementSpec.NONE : refinement;
        }

        public PrimType(PrimKind kind) {
            this(kind, RefinementSpec.NONE);
        }
    }

    record OptType(HirType element) implements HirType {
        public OptType {
            Objects.requireNonNull(element, "element");
        }
    }

    record ListType(HirType element) implements HirType {
        public ListType {
            Objects.requireNonNull(element, "element");
        }
    }

    record MapType(HirType key, HirType value) implements HirType {
        public MapType {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }
    }

    record PageType(HirType item) implements HirType {
        public PageType {
            Objects.requireNonNull(item, "item");
        }
    }

    record EnumType(String name, List<String> variants) implements HirType {
        public EnumType {
            Objects.requireNonNull(name, "name");
            variants = List.copyOf(variants);
        }
    }

    record UnionType(String name, List<VariantSpec> variants) implements HirType {
        public UnionType {
            Objects.requireNonNull(name, "name");
            variants = List.copyOf(variants);
        }
    }

    record RecordType(
            String name,
            String tableName,
            boolean linear,
            boolean open,
            List<FieldSpec> fields,
            Map<String, FieldSpec> fieldsByName
    ) implements HirType {
        public RecordType(String name, String tableName, boolean linear, boolean open, List<FieldSpec> fields) {
            this(name, tableName, linear, open, fields, indexFields(fields));
        }

        public RecordType(String name, String tableName, boolean linear, List<FieldSpec> fields) {
            this(name, tableName, linear, false, fields, indexFields(fields));
        }

        private static Map<String, FieldSpec> indexFields(List<FieldSpec> fields) {
            Map<String, FieldSpec> m = new LinkedHashMap<>();
            if (fields != null) {
                for (FieldSpec f : fields) {
                    m.put(f.name(), f);
                }
            }
            return Collections.unmodifiableMap(m);
        }

        public FieldSpec field(String fieldName) {
            return fieldsByName.get(fieldName);
        }
    }

    record FuncType(List<HirType> params, HirType returnType) implements HirType {
        public FuncType {
            params = List.copyOf(params);
            Objects.requireNonNull(returnType, "returnType");
        }
    }

    record SpecialType(String name, boolean linear) implements HirType {
        public static final SpecialType HTTP_OUT = new SpecialType("HttpOut", false);
        public static final SpecialType FIELD_VIOLATION = new SpecialType("FieldViolation", false);
        public static final SpecialType TX = new SpecialType("Tx", true);
    }

    record TypeVar(String name) implements HirType {
        public TypeVar {
            Objects.requireNonNull(name, "name");
        }
    }

    PrimType STR = new PrimType(PrimKind.STR);
    PrimType INT = new PrimType(PrimKind.INT);
    PrimType DEC = new PrimType(PrimKind.DEC);
    PrimType BOOL = new PrimType(PrimKind.BOOL);
    PrimType UUID = new PrimType(PrimKind.UUID);
    PrimType TIME = new PrimType(PrimKind.TIME);
    PrimType DATE = new PrimType(PrimKind.DATE);
    PrimType BYTES = new PrimType(PrimKind.BYTES);
    PrimType UNIT = new PrimType(PrimKind.UNIT);
    PrimType ANY = new PrimType(PrimKind.ANY);

    default boolean isLinear() {
        return switch (this) {
            case SpecialType sp -> sp.linear();
            case RecordType rec -> rec.linear();
            default -> false;
        };
    }

    default String display() {
        return switch (this) {
            case PrimType p -> p.kind().name().toLowerCase();
            case OptType o -> "opt[" + o.element().display() + "]";
            case ListType l -> "list[" + l.element().display() + "]";
            case MapType m -> "map[" + m.key().display() + ", " + m.value().display() + "]";
            case PageType pg -> "page[" + pg.item().display() + "]";
            case EnumType en -> en.name();
            case UnionType un -> un.name();
            case RecordType rec -> rec.name();
            case FuncType fn -> "fn -> " + fn.returnType().display();
            case SpecialType sp -> sp.name();
            case TypeVar tv -> tv.name();
        };
    }
}
