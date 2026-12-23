package com.inframesh.node.dto.connection;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.inframesh.node.enums.NodeRequestOutcome;

import java.util.List;

/**
 * Payload of {@link com.inframesh.node.enums.NodeMessageType#REQUEST_ENDED} (since 0.1.15): Worker requests received on an
 * <em>earlier</em> connection of this node that no longer run here. Only the fact - never a prompt, result or error text. Console
 * uses it to release the requests' capacity slots and answers with {@link NodeRequestsEndedAck}.
 */
public record NodeRequestsEnded(List<Ended> requests) {

    /**
     * WebSocket subprotocol a node offers in its handshake; Console selects it when it understands REQUEST_ENDED and answers it.
     * A node sends REQUEST_ENDED only on a connection where Console selected it.
     */
    public static final String SUBPROTOCOL = "inframesh.request-ended.v1";

    /** The most requests in one message; a node with more sends several messages. */
    public static final int MAX_REQUESTS = 256;

    /** @param outcome how the handler ended, for logs only; {@code null} for a value this version does not know */
    public record Ended(String requestId, @JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL) NodeRequestOutcome outcome) {
    }
}
