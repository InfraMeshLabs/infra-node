package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Where an AI model actually runs when a Worker selects it.
 * Router uses this to decide whether a Worker is safe for a private request.
 */
@JsonDeserialize(using = WireEnumDeserializer.class)
public enum ExecutionLocation {

    /**
     * Runs on infrastructure the user or InfraMesh manages/controls.
     */
    LOCAL,

    /**
     * Request data leaves to an external AI provider.
     */
    EXTERNAL
}
