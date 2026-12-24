package com.inframesh.node.dto.worker;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.inframesh.node.enums.WireEnumDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Answer of {@code GET /api/v1/calls/{callId}} ({@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS}).
 *
 * @param status   {@code null} for a value this version does not know - treat it as {@link Status#UNKNOWN}
 * @param declared whether the call's handler described its work with {@code WorkerCalls}; {@code null} (left out on the wire) when the
 *                 node cannot say. {@code false} only with {@link Status#UNKNOWN}, and only for exactly this call: it was cancelled, and
 *                 its handler can no longer declare anything. A missing value never means {@code false}
 */
public record DirectCallStatusResponse(@JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL) Status status,
                                       @JsonInclude(JsonInclude.Include.NON_NULL) Boolean declared) {

    @JsonDeserialize(using = WireEnumDeserializer.class)
    public enum Status {
        /** The call's handler has not ended. */
        RUNNING,
        /** The call's handler has ended here and will not run again. Not a statement about an external runtime. */
        FINISHED,
        /**
         * The node cannot tell: it never saw the call, forgot it (limits, restart), could not observe its end (then
         * {@link DirectCallStatusResponse#declared} is {@code false}), or the token is not the call's. Never to be read as
         * {@link #FINISHED}.
         */
        UNKNOWN
    }
}
