package io.github.sathwikkotha.guardrails.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool schema descriptor that automatically injects a required "confirmed" boolean
 * parameter on mutating actions so two-phase confirmation is enforced at schema and runtime levels.
 */
public record ToolDefinition(
        String name,
        String description,
        Map<String, Object> inputSchema,
        boolean mutating,
        String requiredModule
) {
    @SuppressWarnings("unchecked")
    public Map<String, Object> toOpenAiFunctionTool() {
        Map<String, Object> schema = inputSchema == null ? Map.of("type", "object", "properties", Map.of()) : inputSchema;
        if (mutating) {
            Map<String, Object> properties = new LinkedHashMap<>(
                    (Map<String, Object>) schema.getOrDefault("properties", Map.of()));
            properties.put("confirmed", Map.of(
                    "type", "boolean",
                    "description", "Set true only after explicit user confirmation; must be false on first attempt."
            ));
            List<Object> required = new ArrayList<>((List<Object>) schema.getOrDefault("required", List.of()));
            if (!required.contains("confirmed")) {
                required.add("confirmed");
            }
            Map<String, Object> updated = new LinkedHashMap<>(schema);
            updated.put("properties", properties);
            updated.put("required", required);
            schema = updated;
        }
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("type", "function");
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", schema);
        return fn;
    }
}
