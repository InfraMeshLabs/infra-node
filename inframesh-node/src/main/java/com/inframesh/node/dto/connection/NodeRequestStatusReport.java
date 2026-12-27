package com.inframesh.node.dto.connection;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.inframesh.node.dto.worker.DirectCallStatusResponse.Status;

import java.util.List;

/**
 * Payload of {@link com.inframesh.node.enums.NodeMessageType#REQUEST_STATUS_REPORT} (since 0.1.15): the node's answer to one
 * {@link NodeRequestStatusQuery}, about the moment it was read.
 *
 * @param queryId {@code messageId} of the question - an answer that comes late or twice is told from the current one by it
 */
public record NodeRequestStatusReport(String queryId, List<RequestStatus> requests) {

    /**
     * The same meaning as {@link com.inframesh.node.dto.worker.DirectCallStatusResponse}.
     *
     * @param status   {@code RUNNING}: taken and not over. {@code FINISHED}: over, exactly what {@code REQUEST_ENDED} would say.
     *                 {@code UNKNOWN} (or {@code null}, a value this version does not know): this process cannot tell - never "over"
     * @param declared {@code true} only with {@code RUNNING}, when the handler described its work with {@code WorkerCalls}; left out otherwise
     */
    public record RequestStatus(String requestId, @JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL) Status status,
                                @JsonInclude(JsonInclude.Include.NON_NULL) Boolean declared) {
    }
}
