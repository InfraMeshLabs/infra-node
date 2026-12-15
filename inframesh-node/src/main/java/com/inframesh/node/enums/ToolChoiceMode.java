package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Provider-independent tool-use policy.
 */
@JsonDeserialize(using = WireEnumDeserializer.class)
public enum ToolChoiceMode {
    AUTO,
    NONE,
    REQUIRED,
    TOOL
}
