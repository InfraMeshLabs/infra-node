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
 * <p>
 * A Worker's format capabilities cover both {@code invoke} and {@code stream}: a Worker that streams declares a format only when
 * it serves that format streamed as well. Two more declarations qualify them:
 * <ul>
 *     <li>{@link #STRUCTURED_OUTPUT_WITH_TOOLS} - the declared formats also work in a request that offers tools.</li>
 *     <li>{@link #DIRECT_PROTOCOL_V2} - the node serves the DIRECT v2 endpoints ({@link com.inframesh.node.controller.NodeEndpoints}).</li>
 * </ul>
 * Neither implies a format on its own, and upgrading the SDK declares neither.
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
    ROUTING_RESPONSE_SCHEMA_SENSITIVITY,

    /**
     * Worker: the declared {@code STRUCTURED_OUTPUT_*} formats also work when the request offers tools
     * ({@link com.inframesh.node.dto.worker.WorkerRequest#offersTools()}) - the runtime can still call a tool and still follows
     * the format when it answers. Declare it only when that holds for every declared format; it adds no format by itself.
     * Without it a request offering tools together with a format is refused ({@link com.inframesh.node.connection.ResponseFormatGuard}).
     */
    STRUCTURED_OUTPUT_WITH_TOOLS,

    /**
     * DIRECT: the node serves the v2 endpoints - a Worker {@code POST /api/v2/invoke} (and {@code /api/v2/stream} when it streams),
     * a Router {@code POST /api/v2/route} - with {@link com.inframesh.node.connection.ResponseFormatGuard} checked before any work.
     * Console sends a request carrying a response format / schema to a DIRECT node only on these paths: an older node has no
     * such path and refuses it (404) before running anything, where the v1 paths would silently ignore the format. It says
     * nothing about which formats are served, and is not used over OUTBOUND.
     */
    DIRECT_PROTOCOL_V2;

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
