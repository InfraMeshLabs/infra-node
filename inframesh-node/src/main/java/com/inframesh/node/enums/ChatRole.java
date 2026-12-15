package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(using = WireEnumDeserializer.class)
public enum ChatRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL
}
