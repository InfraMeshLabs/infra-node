package com.inframesh.node.enums;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;

/**
 * Optional request features a node declares it actually implements ({@code infra.node.capabilities}).
 * A node reports them in its health ({@code NodeHealthResponse.capabilities}) so Console can route a
 * request only to nodes that can serve it.
 * <p>
 * Nothing is supported by default: a node built on this SDK, an older SDK that predates this field, a
 * missing or unknown capability all mean "not supported". Declaring a capability is a promise about the
 * node's own runtime adapter - the SDK does not run or verify the runtime.
 * <p>
 * Worker - executing structured output ({@link com.inframesh.node.dto.ResponseFormat}):
 * <ul>
 *     <li>{@link #STRUCTURED_OUTPUT_JSON_OBJECT} - {@code JSON_OBJECT} (JSON mode)</li>
 *     <li>{@link #STRUCTURED_OUTPUT_JSON_SCHEMA} - {@code JSON_SCHEMA} with {@code strict} false / absent</li>
 *     <li>{@link #STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT} - {@code JSON_SCHEMA} with {@code strict} true (the runtime
 *     enforces the schema); it also covers non-strict schemas</li>
 * </ul>
 * Router - {@link #ROUTING_RESPONSE_SCHEMA_SENSITIVITY}: the {@code AUTO} sensitivity judgment includes the schema.
 */
public enum NodeCapability {
    STRUCTURED_OUTPUT_JSON_OBJECT,
    STRUCTURED_OUTPUT_JSON_SCHEMA,
    STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT,

    /**
     * Router: its {@code AUTO} sensitivity judgment also covers {@code RoutingRequest.responseFormat} (the JSON schema's
     * names, descriptions and values), not only the messages. Says nothing about executing structured output - that is
     * the Worker's {@code STRUCTURED_OUTPUT_*}. Without it Console must not let a request carrying a schema reach an
     * External Worker on the Router's {@code AUTO} judgment.
     */
    ROUTING_RESPONSE_SCHEMA_SENSITIVITY;

    /**
     * Reads reported capability names: unknown names (from a newer node) and nulls are dropped, never an error,
     * so a reader only ever acts on capabilities it understands.
     */
    public static Set<NodeCapability> parse(Collection<String> names) {
        Set<NodeCapability> known = EnumSet.noneOf(NodeCapability.class);
        if (names == null) {
            return known;
        }
        for (String name : names) {
            for (NodeCapability capability : values()) {
                if (capability.name().equals(name)) {
                    known.add(capability);
                }
            }
        }
        return known;
    }
}
