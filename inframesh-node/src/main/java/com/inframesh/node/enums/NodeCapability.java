package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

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
 * <p>
 * Worker - tool calling (since {@code 0.1.10}, capability revision {@link com.inframesh.node.dto.NodeHealthResponse#CAPABILITY_REVISION}):
 * <ul>
 *     <li>{@link #TOOL_CALLING} - the base tool contract; the two below add a forced {@code toolChoice} on top of it and mean
 *     nothing without it.</li>
 *     <li>{@link #TOOL_CHOICE_REQUIRED} - {@code toolChoice} {@code REQUIRED}.</li>
 *     <li>{@link #TOOL_CHOICE_NAMED} - {@code toolChoice} {@code TOOL} (a named function).</li>
 * </ul>
 * Like the formats they cover {@code invoke} and {@code stream}. None of them says anything about formats together with
 * tools - that stays {@link #STRUCTURED_OUTPUT_WITH_TOOLS}. {@link com.inframesh.node.connection.ToolCallingGuard} applies them.
 */
@JsonDeserialize(using = WireEnumDeserializer.class)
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
    DIRECT_PROTOCOL_V2,

    /**
     * Worker: tool calling - new tool definitions under {@code AUTO} / {@code NONE}, earlier assistant tool calls and tool results
     * in {@code messages}, in {@code invoke} and {@code stream}. Without it a request that offers tools
     * ({@link com.inframesh.node.dto.worker.WorkerRequest#offersTools()}) or carries tool history is refused.
     */
    TOOL_CALLING,

    /** Worker: {@code toolChoice} {@code REQUIRED} (the model must call some tool). Only together with {@link #TOOL_CALLING}. */
    TOOL_CHOICE_REQUIRED,

    /** Worker: {@code toolChoice} {@code TOOL} (the model must call the named function). Only together with {@link #TOOL_CALLING}. */
    TOOL_CHOICE_NAMED,

    /**
     * DIRECT Worker: the node serves the v3 endpoints ({@code POST /api/v3/invoke}, and {@code /api/v3/stream} when it streams) with
     * {@link com.inframesh.node.connection.ResponseFormatGuard} and then {@link com.inframesh.node.connection.ToolCallingGuard} checked
     * before any work. Console sends a request whose acceptance depends on the revision-2 tool capabilities only on these paths, so a
     * node replaced by an older one at the same endpoint refuses it (404) instead of running a forced tool choice as {@code AUTO}.
     * It does not imply {@link #DIRECT_PROTOCOL_V2} or any tool / format capability, and is not used over OUTBOUND.
     */
    DIRECT_PROTOCOL_V3,

    /**
     * DIRECT Router (since {@code 0.1.12}): takes part in the DIRECT route cancel contract
     * ({@link com.inframesh.node.controller.NodeEndpoints#ROUTE_CANCEL}). Declaring it makes the SDK track each route call carrying
     * {@link com.inframesh.node.controller.NodeEndpoints#ROUTE_CALL_ID_HEADER} and serve the cancel endpoint, which interrupts the
     * thread running that call. Console sends the header and the cancel only to a Router reporting it. Declare it only when the
     * Router's route handler is a synchronous Servlet handler (it runs on the request thread); a reactive application declaring it
     * fails startup. It promises a signal to the handler, not that the handler or its runtime stops. Not used over OUTBOUND (that
     * has its own CANCEL) and means nothing on a Worker.
     */
    DIRECT_ROUTE_CANCEL,

    /**
     * DIRECT Worker (since {@code 0.1.15}): the node remembers which DIRECT inference calls run or have ended and answers
     * {@link com.inframesh.node.controller.NodeEndpoints#CALL_STATUS} for one call, so that a Console taking over from a killed one can
     * release the capacity of calls that are really over instead of waiting for its lease to expire. Declaring it makes the SDK do all
     * of it, with one addition for a WebFlux Worker whose invoke handler blocks: run that work through
     * {@link com.inframesh.node.worker.WorkerCalls#blocking}. It is about the handler, not a promise that an external runtime stopped.
     * Console sends the call headers only to a Worker reporting it. Not used over OUTBOUND, and means nothing on a Router (a routing
     * decision holds no capacity).
     */
    DIRECT_WORKER_CALL_STATUS,

    /**
     * OUTBOUND Worker (since {@code 0.1.15}): the node answers {@link NodeMessageType#REQUEST_STATUS}, so that Console keeps the capacity slot of
     * a request whose client is gone for as long as the work its handler described with {@link com.inframesh.node.worker.WorkerCalls} is
     * confirmed to run. Not to be declared: the SDK adds it to the health of an OUTBOUND connection that serves Worker inference. It means
     * nothing over DIRECT (that has {@link #DIRECT_WORKER_CALL_STATUS}) or on a Router.
     */
    OUTBOUND_WORKER_REQUEST_STATUS;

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
