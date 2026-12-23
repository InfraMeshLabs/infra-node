package com.inframesh.node.dto.connection;

import java.util.List;

/**
 * Payload of {@link com.inframesh.node.enums.NodeMessageType#REQUEST_ENDED_ACK} (since 0.1.15): Console is done with these reported
 * ends - its capacity store confirmed that none of them holds a slot of this node any more - so the node may forget them. It does
 * not say whether a slot had existed: an unknown, expired, already released or foreign id is acknowledged the same way.
 */
public record NodeRequestsEndedAck(List<String> requestIds) {
}
