package com.inframesh.node.connection;

import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeCapability;

import java.util.Set;

/**
 * Refuses a {@link WorkerRequest#responseFormat()} the Worker does not declare ({@code infra.node.capabilities}) or one
 * that breaks the format contract, before the Worker's handler runs - so an unsupported structured-output request is
 * never served as ordinary text. Fails with {@link NodeRequestException} code
 * {@link NodeError#UNSUPPORTED_RESPONSE_FORMAT}.
 * <p>
 * A format in a request that offers tools ({@link WorkerRequest#offersTools()}) also needs
 * {@link NodeCapability#STRUCTURED_OUTPUT_WITH_TOOLS}. A Router's {@link RoutingRequest#responseFormat()} carrying a JSON schema
 * needs {@link NodeCapability#ROUTING_RESPONSE_SCHEMA_SENSITIVITY}. Console applies the same Worker rule ({@link #supports})
 * when it picks a Worker.
 * <p>
 * OUTBOUND: the auto-configuration wraps the Worker's (and Router's) request / stream handlers with {@link #wrap}. DIRECT: the
 * SDK does not own the node's inference / routing endpoints, so call {@link #check} from them.
 */
public final class ResponseFormatGuard {

    private ResponseFormatGuard() {
    }

    /**
     * Whether a Worker declaring {@code capabilities} can serve this request's format (the format itself is not validated):
     * always without a format (or {@code TEXT}); otherwise {@link ResponseFormat#isSupportedBy} and, when the request offers
     * tools, {@link NodeCapability#STRUCTURED_OUTPUT_WITH_TOOLS}.
     */
    public static boolean supports(WorkerRequest request, Set<NodeCapability> capabilities) {
        ResponseFormat format = request == null ? null : request.responseFormat();
        if (format == null || format.type() == ResponseFormat.Type.TEXT) {
            return true;
        }
        Set<NodeCapability> declared = capabilities == null ? Set.of() : capabilities;
        return format.isSupportedBy(declared) && (!request.offersTools() || declared.contains(NodeCapability.STRUCTURED_OUTPUT_WITH_TOOLS));
    }

    /** Does nothing for a request without a format (or {@code TEXT}). */
    public static void check(WorkerRequest request, Set<NodeCapability> capabilities) {
        ResponseFormat format = request == null ? null : request.responseFormat();
        if (format == null) {
            return;
        }
        validate(format);
        if (!format.isSupportedBy(capabilities)) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT,
                    "This worker does not support response format " + format.type()
                            + (format.jsonSchema() != null && format.jsonSchema().isStrict() ? " (strict)" : ""));
        }
        if (!supports(request, capabilities)) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT,
                    "This worker does not support response format " + format.type() + " together with tools");
        }
    }

    /**
     * Router side: does nothing without a format; refuses a malformed one, and a JSON schema unless the Router declares
     * {@link NodeCapability#ROUTING_RESPONSE_SCHEMA_SENSITIVITY} - a Router that does not judge the schema must not route on it.
     */
    public static void check(RoutingRequest request, Set<NodeCapability> capabilities) {
        ResponseFormat format = request == null ? null : request.responseFormat();
        if (format == null) {
            return;
        }
        validate(format);
        if (format.type() == ResponseFormat.Type.JSON_SCHEMA
                && (capabilities == null || !capabilities.contains(NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY))) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT,
                    "This router does not judge the sensitivity of a response schema");
        }
    }

    private static void validate(ResponseFormat format) {
        try {
            format.validate();
        } catch (IllegalArgumentException e) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT, e.getMessage());
        }
    }

    private static void checkAny(Object request, Set<NodeCapability> capabilities) {
        if (request instanceof WorkerRequest worker) {
            check(worker, capabilities);
        } else if (request instanceof RoutingRequest routing) {
            check(routing, capabilities);
        }
    }

    private static boolean guarded(Class<?> requestType) {
        return WorkerRequest.class.equals(requestType) || RoutingRequest.class.equals(requestType);
    }

    /** {@code handler} with {@link #check} in front when it serves {@link WorkerRequest} / {@link RoutingRequest}; any other handler unchanged. */
    public static <Q, R> NodeRequestHandler<Q, R> wrap(NodeRequestHandler<Q, R> handler, Set<NodeCapability> capabilities) {
        if (handler == null || !guarded(handler.requestType())) {
            return handler;
        }
        return NodeRequestHandler.of(handler.requestType(), request -> {
            checkAny(request, capabilities);
            return handler.handle(request);
        });
    }

    /** {@code handler} with {@link #check} in front when it serves {@link WorkerRequest} / {@link RoutingRequest}; any other handler unchanged. */
    public static <Q, T> NodeStreamRequestHandler<Q, T> wrap(NodeStreamRequestHandler<Q, T> handler, Set<NodeCapability> capabilities) {
        if (handler == null || !guarded(handler.requestType())) {
            return handler;
        }
        return NodeStreamRequestHandler.of(handler.requestType(), request -> {
            checkAny(request, capabilities);
            return handler.handle(request);
        });
    }
}
