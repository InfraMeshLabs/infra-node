package com.inframesh.node.enums;

import tools.jackson.databind.annotation.JsonDeserialize;

/** How an inference request ended on the node ({@link NodeMessageType#REQUEST_ENDED}). It carries no result. */
@JsonDeserialize(using = WireEnumDeserializer.class)
public enum NodeRequestOutcome {
    /** The handler returned a result, or its stream completed. */
    COMPLETED,
    /** The handler or its stream failed, or the request never reached the handler because it was invalid or expired. */
    FAILED,
    /** The request was cancelled (CANCEL, deadline or connection loss) and its handler call has returned or never started. */
    CANCELLED
}
