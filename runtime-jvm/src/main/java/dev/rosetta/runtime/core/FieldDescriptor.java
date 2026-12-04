package dev.rosetta.runtime.core;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Complete field metadata and inline refinement constraints for strict boundary validation,
 * persistence constraints, and GDPR privacy scrubbing.
 */
public record FieldDescriptor(
        String name,
        FieldKind kind,
        boolean required,
        Object defaultValue,
        Integer minLen,
        Integer maxLen,
        Pattern pattern,
        BigDecimal minDec,
        BigDecimal exclusiveMinDec,
        BigDecimal maxDec,
        Long minInt,
        Long maxInt,
        List<String> enumValues,
        Sensitivity sensitivity,
        boolean primaryKey,
        String uniqueConstraint,
        SchemaDescriptor nestedSchema,
        FieldDescriptor elementDescriptor,
        boolean internal
) {
    public FieldDescriptor {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        enumValues = enumValues == null ? List.of() : List.copyOf(enumValues);
        sensitivity = sensitivity == null ? Sensitivity.NONE : sensitivity;
    }

    public FieldDescriptor(
            String name,
            FieldKind kind,
            boolean required,
            Object defaultValue,
            Integer minLen,
            Integer maxLen,
            Pattern pattern,
            BigDecimal minDec,
            BigDecimal exclusiveMinDec,
            BigDecimal maxDec,
            Long minInt,
            Long maxInt,
            List<String> enumValues,
            Sensitivity sensitivity,
            boolean primaryKey,
            String uniqueConstraint,
            SchemaDescriptor nestedSchema,
            FieldDescriptor elementDescriptor
    ) {
        this(name, kind, required, defaultValue, minLen, maxLen, pattern,
                minDec, exclusiveMinDec, maxDec, minInt, maxInt, enumValues,
                sensitivity, primaryKey, uniqueConstraint, nestedSchema, elementDescriptor, false);
    }

    public static Builder builder(String name, FieldKind kind) {
        return new Builder(name, kind);
    }

    public static FieldDescriptor str(String name, boolean required, Integer minLen, Integer maxLen, String regex) {
        return builder(name, FieldKind.STR)
                .required(required)
                .minLen(minLen)
                .maxLen(maxLen)
                .pattern(regex)
                .build();
    }

    public static FieldDescriptor intField(String name, boolean required, Long minInt, Long maxInt) {
        return builder(name, FieldKind.INT)
                .required(required)
                .minInt(minInt)
                .maxInt(maxInt)
                .build();
    }

    public static FieldDescriptor dec(String name, boolean required, BigDecimal minDec, BigDecimal exclusiveMinDec) {
        return builder(name, FieldKind.DEC)
                .required(required)
                .minDec(minDec)
                .exclusiveMinDec(exclusiveMinDec)
                .build();
    }

    public static FieldDescriptor uuid(String name, boolean required) {
        return builder(name, FieldKind.UUID).required(required).build();
    }

    public static FieldDescriptor time(String name, boolean required) {
        return builder(name, FieldKind.TIME).required(required).build();
    }

    public static FieldDescriptor date(String name, boolean required) {
        return builder(name, FieldKind.DATE).required(required).build();
    }

    public static FieldDescriptor bool(String name, boolean required) {
        return builder(name, FieldKind.BOOL).required(required).build();
    }

    public static FieldDescriptor enumField(String name, boolean required, List<String> allowedValues) {
        return builder(name, FieldKind.ENUM)
                .required(required)
                .enumValues(allowedValues)
                .build();
    }

    public static FieldDescriptor opt(String name, FieldDescriptor inner) {
        return builder(name, FieldKind.OPT)
                .required(false)
                .elementDescriptor(inner)
                .sensitivity(inner.sensitivity())
                .build();
    }

    public static FieldDescriptor list(String name, boolean required, FieldDescriptor element) {
        return builder(name, FieldKind.LIST)
                .required(required)
                .elementDescriptor(element)
                .build();
    }

    public static FieldDescriptor record(String name, boolean required, SchemaDescriptor schema) {
        return builder(name, FieldKind.RECORD)
                .required(required)
                .nestedSchema(schema)
                .build();
    }

    public static final class Builder {
        private final String name;
        private final FieldKind kind;
        private boolean required = true;
        private Object defaultValue;
        private Integer minLen;
        private Integer maxLen;
        private Pattern pattern;
        private BigDecimal minDec;
        private BigDecimal exclusiveMinDec;
        private BigDecimal maxDec;
        private Long minInt;
        private Long maxInt;
        private List<String> enumValues = List.of();
        private Sensitivity sensitivity = Sensitivity.NONE;
        private boolean primaryKey;
        private String uniqueConstraint;
        private SchemaDescriptor nestedSchema;
        private FieldDescriptor elementDescriptor;
        private boolean internal;

        private Builder(String name, FieldKind kind) {
            this.name = Objects.requireNonNull(name, "name");
            this.kind = Objects.requireNonNull(kind, "kind");
            if (kind == FieldKind.OPT) {
                this.required = false;
            }
        }

        public Builder required(boolean required) {
            this.required = required;
            return this;
        }

        public Builder defaultValue(Object defaultValue) {
            this.defaultValue = defaultValue;
            return this;
        }

        public Builder minLen(Integer minLen) {
            this.minLen = minLen;
            return this;
        }

        public Builder maxLen(Integer maxLen) {
            this.maxLen = maxLen;
            return this;
        }

        public Builder pattern(String regex) {
            this.pattern = regex == null ? null : Pattern.compile(regex, Pattern.DOTALL);
            return this;
        }

        public Builder compiledPattern(Pattern pattern) {
            this.pattern = pattern;
            return this;
        }

        public Builder minDec(BigDecimal minDec) {
            this.minDec = minDec;
            return this;
        }

        public Builder exclusiveMinDec(BigDecimal exclusiveMinDec) {
            this.exclusiveMinDec = exclusiveMinDec;
            return this;
        }

        public Builder maxDec(BigDecimal maxDec) {
            this.maxDec = maxDec;
            return this;
        }

        public Builder minInt(Long minInt) {
            this.minInt = minInt;
            return this;
        }

        public Builder maxInt(Long maxInt) {
            this.maxInt = maxInt;
            return this;
        }

        public Builder enumValues(List<String> enumValues) {
            this.enumValues = enumValues == null ? List.of() : List.copyOf(enumValues);
            return this;
        }

        public Builder sensitivity(Sensitivity sensitivity) {
            this.sensitivity = sensitivity == null ? Sensitivity.NONE : sensitivity;
            return this;
        }

        public Builder primaryKey(boolean primaryKey) {
            this.primaryKey = primaryKey;
            return this;
        }

        public Builder uniqueConstraint(String uniqueConstraint) {
            this.uniqueConstraint = uniqueConstraint;
            return this;
        }

        public Builder nestedSchema(SchemaDescriptor nestedSchema) {
            this.nestedSchema = nestedSchema;
            return this;
        }

        public Builder elementDescriptor(FieldDescriptor elementDescriptor) {
            this.elementDescriptor = elementDescriptor;
            return this;
        }

        public Builder internal(boolean internal) {
            this.internal = internal;
            return this;
        }

        public FieldDescriptor build() {
            return new FieldDescriptor(
                    name,
                    kind,
                    required,
                    defaultValue,
                    minLen,
                    maxLen,
                    pattern,
                    minDec,
                    exclusiveMinDec,
                    maxDec,
                    minInt,
                    maxInt,
                    enumValues,
                    sensitivity,
                    primaryKey,
                    uniqueConstraint,
                    nestedSchema,
                    elementDescriptor,
                    internal
            );
        }
    }
}
