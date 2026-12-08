package com.inframesh.node.dto.connection;

/**
 * Payload of {@link com.inframesh.node.enums.NodeMessageType#ERROR} and
 * {@link com.inframesh.node.enums.NodeMessageType#STREAM_ERROR}. The failed
 * request, if any, is identified by {@link NodeEnvelope#requestId()}.
 *
 * Only a short, client-safe description belongs here - never a stack trace,
 * credential or other internal detail.
 *
 * @param code    machine-readable error code; the constants below are the ones the
 *                connection SDK itself produces, nodes may use their own. May be
 *                {@code null} on messages from senders predating this field.
 * @param message human-readable description
 */
public record NodeError(
        String code,
        String message
) {

    /** The request payload could not be deserialized. */
    public static final String MALFORMED_PAYLOAD = "MALFORMED_PAYLOAD";

    /** The node has no handler for this kind of request. */
    public static final String UNSUPPORTED_REQUEST = "UNSUPPORTED_REQUEST";

    /**
     * The node's handler failed while serving the request. A handler that throws a
     * {@link com.inframesh.node.connection.NodeErrorCarrier} sends its own code instead.
     */
    public static final String REQUEST_FAILED = "REQUEST_FAILED";

    /**
     * Ends a non-streaming REQUEST that Console cancelled (CANCEL): sent once the node's handler call
     * has actually returned - or never started -, never alongside a RESPONSE for the same request.
     */
    public static final String CANCELLED = "CANCELLED";

    /**
     * A Worker received a {@code WorkerRequest.responseFormat} it does not declare as supported
     * ({@code infra.node.capabilities}), or one that breaks the format contract. Sent before the handler runs.
     */
    public static final String UNSUPPORTED_RESPONSE_FORMAT = "UNSUPPORTED_RESPONSE_FORMAT";

    /**
     * A Worker received a request that offers tools or carries tool history without declaring
     * {@code TOOL_CALLING}. Sent before the handler runs ({@code ToolCallingGuard}); a Worker may also throw it itself.
     */
    public static final String UNSUPPORTED_TOOL_CALLING = "UNSUPPORTED_TOOL_CALLING";

    /**
     * A Worker received a forced {@code toolChoice} ({@code REQUIRED} / a named function) it does not declare
     * ({@code TOOL_CHOICE_REQUIRED} / {@code TOOL_CHOICE_NAMED}). Sent before the handler runs; a Worker may also throw it itself.
     */
    public static final String UNSUPPORTED_TOOL_CHOICE = "UNSUPPORTED_TOOL_CHOICE";
}
