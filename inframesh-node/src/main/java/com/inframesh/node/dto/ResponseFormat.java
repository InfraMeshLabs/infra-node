package com.inframesh.node.dto;

import com.inframesh.node.enums.WireEnumDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import com.inframesh.node.enums.NodeCapability;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Requested output format of an inference ({@code WorkerRequest.responseFormat}, and {@code RoutingRequest.responseFormat}
 * so a Router can judge the schema too). Absent / {@code null}
 * and {@link Type#TEXT} mean ordinary text output, exactly as before this field existed.
 * <p>
 * {@link Type#JSON_SCHEMA} carries {@link JsonSchema}: {@code name} (required, {@code [A-Za-z0-9_-]}, at most 64),
 * optional {@code description}, {@code schema} (required JSON object, passed on as-is - never resolved or
 * fetched; only same-document references are allowed, see {@link #validate()}) and optional {@code strict} (default false). {@link Type#TEXT} and {@link Type#JSON_OBJECT} carry no
 * {@code jsonSchema}.
 * <p>
 * The SDK only transports and checks this contract ({@link #validate()}, {@link #isSupportedBy(Set)}); whether
 * the output really follows the format is up to the node's runtime.
 */
public record ResponseFormat(
        Type type,
        JsonSchema jsonSchema
) {

    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @JsonDeserialize(using = WireEnumDeserializer.class)
    public enum Type {
        TEXT,
        JSON_OBJECT,
        JSON_SCHEMA
    }

    public record JsonSchema(
            String name,
            String description,
            JsonNode schema,
            Boolean strict
    ) {
        public boolean isStrict() {
            return Boolean.TRUE.equals(strict);
        }
    }

    public static ResponseFormat jsonObject() {
        return new ResponseFormat(Type.JSON_OBJECT, null);
    }

    public static ResponseFormat jsonSchema(String name, JsonNode schema, boolean strict) {
        return new ResponseFormat(Type.JSON_SCHEMA, new JsonSchema(name, null, schema, strict));
    }

    /**
     * Checks the contract above.
     *
     * @throws IllegalArgumentException with a short client-safe reason (never the schema itself)
     */
    public void validate() {
        if (type == null) {
            throw new IllegalArgumentException("responseFormat.type is required");
        }
        if (type != Type.JSON_SCHEMA) {
            if (jsonSchema != null) {
                throw new IllegalArgumentException("responseFormat.jsonSchema is only allowed with type JSON_SCHEMA");
            }
            return;
        }
        if (jsonSchema == null) {
            throw new IllegalArgumentException("responseFormat.jsonSchema is required for type JSON_SCHEMA");
        }
        if (jsonSchema.name() == null || !NAME.matcher(jsonSchema.name()).matches()) {
            throw new IllegalArgumentException("responseFormat.jsonSchema.name must be 1-64 characters of A-Z, a-z, 0-9, _ or -");
        }
        if (jsonSchema.schema() == null || !jsonSchema.schema().isObject()) {
            throw new IllegalArgumentException("responseFormat.jsonSchema.schema must be a JSON object");
        }
        checkReferences(jsonSchema.schema());
    }

    // Reference keywords whose value names another schema: only a same-document reference ("#..." - a JSON pointer
    // or an anchor) is allowed, so neither InfraMesh nor a runtime ever has a reason to fetch or resolve a URI.
    private static final Set<String> REFERENCES = Set.of("$ref", "$dynamicRef", "$recursiveRef");
    // Keywords whose value maps names to subschemas: the names are data (a property may be called "$ref").
    private static final Set<String> SCHEMA_MAPS = Set.of("properties", "patternProperties", "$defs", "definitions", "dependentSchemas");
    // Keywords whose value is instance data, not a schema: never inspected.
    private static final Set<String> DATA = Set.of("enum", "const", "default", "examples");

    /**
     * Refuses references that could point outside the schema: a {@code $ref} / {@code $dynamicRef} / {@code $recursiveRef}
     * not starting with {@code #}, any {@code $id} (it changes the base URI references resolve against), and a
     * {@code $schema} other than an official {@code json-schema.org} dialect URI. Anchors and same-document references
     * stay allowed. Nothing is resolved or fetched. Depth is bounded by the JSON parser's nesting limit.
     */
    private static void checkReferences(JsonNode schema) {
        if (schema.isArray()) {
            schema.forEach(ResponseFormat::checkReferences);
            return;
        }
        if (!schema.isObject()) {
            return;
        }
        for (Map.Entry<String, JsonNode> field : schema.properties()) {
            String keyword = field.getKey();
            JsonNode value = field.getValue();
            if (REFERENCES.contains(keyword)) {
                if (!value.isString() || !value.asString().startsWith("#")) {
                    throw new IllegalArgumentException("responseFormat.jsonSchema.schema may only use same-document references (" + keyword + " must start with #)");
                }
            } else if ("$id".equals(keyword)) {
                throw new IllegalArgumentException("responseFormat.jsonSchema.schema must not use $id");
            } else if ("$schema".equals(keyword)) {
                if (!value.isString() || !(value.asString().startsWith("https://json-schema.org/") || value.asString().startsWith("http://json-schema.org/"))) {
                    throw new IllegalArgumentException("responseFormat.jsonSchema.schema $schema must be an official json-schema.org dialect");
                }
            } else if (SCHEMA_MAPS.contains(keyword)) {
                if (value.isObject()) {
                    for (Map.Entry<String, JsonNode> named : value.properties()) {
                        checkReferences(named.getValue());
                    }
                }
            } else if (!DATA.contains(keyword)) {
                checkReferences(value);
            }
        }
    }

    /**
     * Whether a node declaring {@code capabilities} can serve this format: {@link Type#TEXT} always;
     * {@link Type#JSON_OBJECT} needs {@link NodeCapability#STRUCTURED_OUTPUT_JSON_OBJECT}; a strict {@link Type#JSON_SCHEMA}
     * needs {@link NodeCapability#STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT}; a non-strict one either schema capability.
     * Console's candidate filter and the node's own check ({@code ResponseFormatGuard}) use this same rule.
     */
    public boolean isSupportedBy(Set<NodeCapability> capabilities) {
        Set<NodeCapability> declared = capabilities == null ? Set.of() : capabilities;
        if (type == Type.JSON_OBJECT) {
            return declared.contains(NodeCapability.STRUCTURED_OUTPUT_JSON_OBJECT);
        }
        if (type == Type.JSON_SCHEMA) {
            return declared.contains(NodeCapability.STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT)
                    || (!(jsonSchema != null && jsonSchema.isStrict()) && declared.contains(NodeCapability.STRUCTURED_OUTPUT_JSON_SCHEMA));
        }
        return true;
    }
}
