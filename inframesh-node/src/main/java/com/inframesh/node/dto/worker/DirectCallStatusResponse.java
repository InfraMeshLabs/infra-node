package com.inframesh.node.dto.worker;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.inframesh.node.enums.WireEnumDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Answer of {@code GET /api/v1/calls/{callId}} ({@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS}).
 *
 * @param status {@code null} for a value this version does not know - treat it as {@link Status#UNKNOWN}
 */
public record DirectCallStatusResponse(@JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL) Status status) {

    @JsonDeserialize(using = WireEnumDeserializer.class)
    public enum Status {
        /** The call's handler has not ended. */
        RUNNING,
        /** The call's handler has ended here and will not run again. Not a statement about an external runtime. */
        FINISHED,
        /**
         * The node cannot tell: it never saw the call, forgot it (limits, restart), could not observe its end, or the token is not
         * the call's. Never to be read as {@link #FINISHED}.
         */
        UNKNOWN
    }
}
