package com.inframesh.node.connection;

import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeCapability;
import org.reactivestreams.Publisher;

import java.util.Set;

/**
 * Refuses a {@link WorkerRequest#responseFormat()} the Worker does not declare ({@code infra.node.capabilities}) or one
 * that breaks the format contract, before the Worker's handler runs - so an unsupported structured-output request is
 * never served as ordinary text. Fails with {@link NodeRequestException} code
 * {@link NodeError#UNSUPPORTED_RESPONSE_FORMAT}.
 * <p>
 * OUTBOUND: the auto-configuration wraps the Worker's request / stream handlers with {@link #wrap}. DIRECT: the SDK does
 * not own the Worker's inference endpoints, so call {@link #check} from them.
 */
public final class ResponseFormatGuard {

    private ResponseFormatGuard() {
    }

    /** Does nothing for a request without a format (or {@code TEXT}). */
    public static void check(WorkerRequest request, Set<NodeCapability> capabilities) {
        ResponseFormat format = request == null ? null : request.responseFormat();
        if (format == null) {
            return;
        }
        try {
            format.validate();
        } catch (IllegalArgumentException e) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT, e.getMessage());
        }
        if (!format.isSupportedBy(capabilities)) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT,
                    "This worker does not support response format " + format.type()
                            + (format.jsonSchema() != null && format.jsonSchema().isStrict() ? " (strict)" : ""));
        }
    }

    /** {@code handler} with {@link #check} in front when it serves {@link WorkerRequest}; any other handler unchanged. */
    @SuppressWarnings("unchecked")
    public static <Q, R> NodeRequestHandler<Q, R> wrap(NodeRequestHandler<Q, R> handler, Set<NodeCapability> capabilities) {
        if (handler == null || !WorkerRequest.class.equals(handler.requestType())) {
            return handler;
        }
        return NodeRequestHandler.of(handler.requestType(), request -> {
            check((WorkerRequest) request, capabilities);
            return handler.handle(request);
        });
    }

    /** {@code handler} with {@link #check} in front when it serves {@link WorkerRequest}; any other handler unchanged. */
    public static <Q, T> NodeStreamRequestHandler<Q, T> wrap(NodeStreamRequestHandler<Q, T> handler, Set<NodeCapability> capabilities) {
        if (handler == null || !WorkerRequest.class.equals(handler.requestType())) {
            return handler;
        }
        return NodeStreamRequestHandler.of(handler.requestType(), request -> {
            check((WorkerRequest) request, capabilities);
            return handler.handle(request);
        });
    }
}
