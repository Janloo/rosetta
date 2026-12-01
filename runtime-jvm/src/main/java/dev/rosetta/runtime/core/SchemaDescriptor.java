package dev.rosetta.runtime.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Closed structural record schema descriptor enforcing {@code additionalProperties: false} by default.
 */
public final class SchemaDescriptor {

    private final String name;
    private final String tableName;
    private final boolean linear;
    private final boolean additionalPropertiesAllowed;
    private final List<FieldDescriptor> fields;
    private final Map<String, FieldDescriptor> fieldsByName;
    private final Map<String, Sensitivity> sensitivityMap;

    public SchemaDescriptor(
            String name,
            String tableName,
            boolean linear,
            boolean additionalPropertiesAllowed,
            List<FieldDescriptor> fields
    ) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.tableName = tableName;
        this.linear = linear;
        this.additionalPropertiesAllowed = additionalPropertiesAllowed;
        this.fields = fields == null ? List.of() : List.copyOf(fields);

        Map<String, FieldDescriptor> byName = new LinkedHashMap<>();
        Map<String, Sensitivity> sensitivities = new LinkedHashMap<>();
        for (FieldDescriptor fd : this.fields) {
            byName.put(fd.name(), fd);
            if (fd.sensitivity() != Sensitivity.NONE) {
                sensitivities.put(fd.name(), fd.sensitivity());
            }
        }
        this.fieldsByName = Collections.unmodifiableMap(byName);
        this.sensitivityMap = Collections.unmodifiableMap(sensitivities);
    }

    public static SchemaDescriptor of(String name, List<FieldDescriptor> fields) {
        return new SchemaDescriptor(name, null, false, false, fields);
    }

    public static SchemaDescriptor empty(String name) {
        return new SchemaDescriptor(name, null, false, false, List.of());
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public String name() {
        return name;
    }

    public String tableName() {
        return tableName;
    }

    public boolean linear() {
        return linear;
    }

    public boolean additionalPropertiesAllowed() {
        return additionalPropertiesAllowed;
    }

    public List<FieldDescriptor> fields() {
        return fields;
    }

    public Map<String, FieldDescriptor> fieldsByName() {
        return fieldsByName;
    }

    public FieldDescriptor field(String fieldName) {
        return fieldsByName.get(fieldName);
    }

    public Map<String, Sensitivity> sensitivityMap() {
        return sensitivityMap;
    }

    public static final class Builder {
        private final String name;
        private String tableName;
        private boolean linear;
        private boolean additionalPropertiesAllowed;
        private final List<FieldDescriptor> fields = new ArrayList<>();

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder tableName(String tableName) {
            this.tableName = tableName;
            return this;
        }

        public Builder linear(boolean linear) {
            this.linear = linear;
            return this;
        }

        public Builder additionalPropertiesAllowed(boolean allowed) {
            this.additionalPropertiesAllowed = allowed;
            return this;
        }

        public Builder field(FieldDescriptor field) {
            this.fields.add(Objects.requireNonNull(field, "field"));
            return this;
        }

        public SchemaDescriptor build() {
            return new SchemaDescriptor(name, tableName, linear, additionalPropertiesAllowed, fields);
        }
    }
}
