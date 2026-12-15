package com.inframesh.node.dto.router;

import com.inframesh.node.enums.WireEnumDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Answer of {@code POST /api/v1/route/cancel} ({@link com.inframesh.node.enums.NodeCapability#DIRECT_ROUTE_CANCEL}), always
 * {@code 200}. It reports what the Router did with the signal - never that the handler or its AI runtime has stopped.
 */
public record DirectRouteCancelResponse(Status status) {

    @JsonDeserialize(using = WireEnumDeserializer.class)
    public enum Status {
        /** The call was running: its handler thread was interrupted (once - a repeated cancel answers this again). */
        CANCEL_REQUESTED,
        /** No handler is running for the call (finished, unknown, or not started yet); if it arrives later it is refused. */
        NOT_RUNNING,
        /** As {@link #NOT_RUNNING}, but the Router's tombstones are full: a later arrival of the call is not refused. */
        NOT_RUNNING_UNRECORDED
    }
}
