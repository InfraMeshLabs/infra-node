package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * State of a node's connection to Console.
 *
 * Independent of node health: a connection can be {@link #CONNECTED}
 * while the node's AI runtime is failing.
 */
@JsonDeserialize(using = WireEnumDeserializer.class)
public enum NodeConnectionState {
    CONNECTED,
    DISCONNECTED,
    RECONNECTING
}
