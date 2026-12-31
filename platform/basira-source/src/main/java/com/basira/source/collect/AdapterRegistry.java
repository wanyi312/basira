package com.basira.source.collect;

import com.basira.source.adapter.SourceAdapter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class AdapterRegistry {

    private final Map<String, SourceAdapter> byName = new LinkedHashMap<>();

    public AdapterRegistry(List<SourceAdapter> adapters) {
        for (SourceAdapter a : adapters) {
            if (byName.put(a.name(), a) != null) {
                throw new IllegalStateException("Duplicate adapter " + a.name());
            }
        }
    }

    public Optional<SourceAdapter> find(String name) {
        return Optional.ofNullable(byName.get(name));
    }

    public Map<String, SourceAdapter> all() {
        return byName;
    }
}
