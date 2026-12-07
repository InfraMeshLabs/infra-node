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
 */
public final class NodeEndpoints {

    public static final String HEALTH = "/api/v1/health";

    public static final String INVOKE = "/api/v1/invoke";
    public static final String STREAM = "/api/v1/stream";
    public static final String ROUTE = "/api/v1/route";

    public static final String INVOKE_V2 = "/api/v2/invoke";
    public static final String STREAM_V2 = "/api/v2/stream";
    public static final String ROUTE_V2 = "/api/v2/route";

    private NodeEndpoints() {
    }
}
