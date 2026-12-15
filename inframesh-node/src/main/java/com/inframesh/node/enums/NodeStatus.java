package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(using = WireEnumDeserializer.class)
public enum NodeStatus {
    UP,
    DOWN
}
