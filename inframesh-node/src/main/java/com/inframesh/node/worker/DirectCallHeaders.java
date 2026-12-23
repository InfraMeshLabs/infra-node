package com.inframesh.node.worker;

import com.inframesh.node.controller.NodeEndpoints;

import java.util.Set;

/** Which requests are tracked, the same on both stacks. */
record DirectCallHeaders(String callId, String token, boolean stream) {

    private static final Set<String> INVOKE = Set.of(NodeEndpoints.INVOKE, NodeEndpoints.INVOKE_V2, NodeEndpoints.INVOKE_V3);
    private static final Set<String> STREAM = Set.of(NodeEndpoints.STREAM, NodeEndpoints.STREAM_V2, NodeEndpoints.STREAM_V3);

    /** {@code null}: not an inference call, or without valid headers (an older Console) - served untracked, exactly as before. */
    static DirectCallHeaders of(String method, String path, String callIdHeader, String token) {
        boolean stream = STREAM.contains(path);
        if (!"POST".equals(method) || !stream && !INVOKE.contains(path)) {
            return null;
        }
        String callId = NodeEndpoints.parseCallId(callIdHeader);
        return callId == null || !DirectCallRegistry.isToken(token) ? null : new DirectCallHeaders(callId, token, stream);
    }
}
