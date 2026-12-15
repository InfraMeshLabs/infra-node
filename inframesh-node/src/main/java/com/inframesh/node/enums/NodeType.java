package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Role of an InfraMesh node.
 */
@JsonDeserialize(using = WireEnumDeserializer.class)
public enum NodeType {
    ROUTER,
    WORKER
}
