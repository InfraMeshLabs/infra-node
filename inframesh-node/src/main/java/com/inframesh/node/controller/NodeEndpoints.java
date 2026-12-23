package com.inframesh.node.controller;

/**
 * DIRECT HTTP paths between Console and a node. The SDK serves only {@link #HEALTH}; a Worker / Router application maps the
 * others to its own handlers.
 * <ul>
 *     <li>v1 ({@link #INVOKE}, {@link #STREAM}, {@link #ROUTE}) - every request without a response format.</li>
 *     <li>v2 ({@link #INVOKE_V2}, {@link #STREAM_V2}, {@link #ROUTE_V2}) - requests carrying a response format (Worker) or a
 *     response schema (Router). Serve them only together with {@link com.inframesh.node.enums.NodeCapability#DIRECT_PROTOCOL_V2},
 *     call {@link com.inframesh.node.connection.ResponseFormatGuard#check} before any work, and never answer 404 / 405 from them
 *     (Console reads those as "v2 not served"). A request without a format is served on v2 exactly as on v1.</li>
 * </ul>
 * A node that serves v2 should check v1 requests too, so a format sent there is refused rather than ignored.
 * <ul>
 *     <li>v3 ({@link #INVOKE_V3}, {@link #STREAM_V3}, Worker only) - requests whose acceptance depends on the revision-2 tool
 *     capabilities (at least a forced {@code toolChoice}); they may carry a response format too. Serve them only together with
 *     {@link com.inframesh.node.enums.NodeCapability#DIRECT_PROTOCOL_V3}, call
 *     {@link com.inframesh.node.connection.ResponseFormatGuard#check} and then {@link com.inframesh.node.connection.ToolCallingGuard#check}
 *     before any work, and never answer 404 / 405 from them (Console reads those as "v3 not served" and does not retry the request
 *     on v1 / v2). A request without tools or a format is served on v3 exactly as on v1. v3 does not imply v2, and v1 / v2 keep
 *     their meaning - a node that serves v3 should apply {@code ToolCallingGuard} on v1 / v2 too.</li>
 * </ul>
 * DIRECT route cancel (since {@code 0.1.12}, Router only, {@link com.inframesh.node.enums.NodeCapability#DIRECT_ROUTE_CANCEL}): Console
 * sends {@link #ROUTE_CALL_ID_HEADER} - a new UUID for every Router call, never the inference request id - on {@link #ROUTE} /
 * {@link #ROUTE_V2}, and {@code POST} {@link #ROUTE_CANCEL} with the same header when it gave up on that call. The SDK serves both
 * sides (it tracks the call around the Router's handler); a node without the capability ignores the header.
 */
public final class NodeEndpoints {

    public static final String HEALTH = "/api/v1/health";

    public static final String INVOKE = "/api/v1/invoke";
    public static final String STREAM = "/api/v1/stream";
    public static final String ROUTE = "/api/v1/route";

    public static final String INVOKE_V2 = "/api/v2/invoke";
    public static final String STREAM_V2 = "/api/v2/stream";
    public static final String ROUTE_V2 = "/api/v2/route";
    public static final String ROUTE_CANCEL = "/api/v1/route/cancel";

    /** Per-call id of a DIRECT route call (a UUID), see {@link #ROUTE_CANCEL}. */
    public static final String ROUTE_CALL_ID_HEADER = "X-Infra-Route-Call-Id";

    public static final String INVOKE_V3 = "/api/v3/invoke";
    public static final String STREAM_V3 = "/api/v3/stream";

    /**
     * Status of one DIRECT inference call (since 0.1.15, Worker only,
     * {@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS}); answers {@code DirectCallStatusResponse}.
     */
    public static final String CALL_STATUS = "/api/v1/calls/{callId}";

    /** Id of a DIRECT inference call (a UUID, new for every call), see {@link #CALL_STATUS}. */
    public static final String WORKER_CALL_ID_HEADER = "X-Infra-Worker-Call-Id";

    /**
     * Secret of that call (32 to 128 URL-safe characters, random for every call): sent with the call, and again to ask for its
     * status. Only ever a header - never in a URL, a log line or an answer.
     */
    public static final String WORKER_CALL_TOKEN_HEADER = "X-Infra-Worker-Call-Token";

    private NodeEndpoints() {
    }

    /** The canonical form of a {@link #ROUTE_CALL_ID_HEADER} value, or null when it is absent or not a UUID. */
    public static String parseRouteCallId(String header) {
        return parseCallId(header);
    }

    /** The canonical form of a {@link #WORKER_CALL_ID_HEADER} / {@link #ROUTE_CALL_ID_HEADER} value, or null when it is absent or not a UUID. */
    public static String parseCallId(String header) {
        if (header == null || header.length() != 36) {
            return null;
        }
        try {
            return java.util.UUID.fromString(header).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
