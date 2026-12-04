package dev.rosetta.runtime.core;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable record map carrying {@code @internal} field visibility metadata so internal columns
 * (e.g. {@code version}) remain readable inside Rosetta artifacts while being omitted automatically
 * from serialized HTTP JSON responses.
 */
public final class RosettaRecord extends AbstractMap<String, Object> {

    private final Map<String, Object> delegate;
    private final Set<String> internalFields;

    public RosettaRecord(Map<String, Object> entries, Set<String> internalFields) {
        this.delegate = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(entries, "entries")));
        this.internalFields = internalFields == null ? Set.of() : Set.copyOf(internalFields);
    }

    public Set<String> internalFields() {
        return internalFields;
    }

    public Map<String, Object> publicView() {
        if (internalFields.isEmpty()) {
            return delegate;
        }
        Map<String, Object> pub = new LinkedHashMap<>(delegate.size());
        for (Entry<String, Object> e : delegate.entrySet()) {
            if (!internalFields.contains(e.getKey())) {
                pub.put(e.getKey(), e.getValue());
            }
        }
        return Collections.unmodifiableMap(pub);
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return delegate.entrySet();
    }

    @Override
    public Object get(Object key) {
        return delegate.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
        return delegate.containsKey(key);
    }
}
