package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Provider-independent reason an assistant turn ended.
 * Runtimes/converters map their own provider-specific values onto this set.
 */
@JsonDeserialize(using = WireEnumDeserializer.class)
public enum FinishReason {
    STOP,
    TOOL_CALLS,
    LENGTH,
    CONTENT_FILTER,
    ERROR
}
