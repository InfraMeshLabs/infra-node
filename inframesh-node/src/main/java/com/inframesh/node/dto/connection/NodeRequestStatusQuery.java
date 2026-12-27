package com.inframesh.node.dto.connection;

import java.util.List;

/**
 * Payload of {@link com.inframesh.node.enums.NodeMessageType#REQUEST_STATUS} (since 0.1.15): Console asks whether these Worker requests
 * still run on this node. Sent only to a node that reported
 * {@link com.inframesh.node.enums.NodeCapability#OUTBOUND_WORKER_REQUEST_STATUS} on this connection; answered with
 * {@link NodeRequestStatusReport}.
 */
public record NodeRequestStatusQuery(List<String> requestIds) {

    /** The most requests in one message; a node may ignore the rest. */
    public static final int MAX_REQUESTS = 256;
}
