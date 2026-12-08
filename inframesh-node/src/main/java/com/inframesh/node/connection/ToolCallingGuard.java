package com.inframesh.node.connection;

import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.ChatRole;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.ToolChoiceMode;

import java.util.Set;

/**
 * Refuses tool use a Worker does not declare ({@code infra.node.capabilities}) before the Worker's handler runs, so a tool
 * request is never served as ordinary text or a forced {@code toolChoice} as {@code AUTO}. Fails with {@link NodeRequestException}
 * code {@link NodeError#UNSUPPORTED_TOOL_CALLING} or {@link NodeError#UNSUPPORTED_TOOL_CHOICE}.
 * <ul>
 *     <li>No tool use ({@link #usesTools}): no tools, empty tools, or {@code NONE} without tool history - always served.</li>
 *     <li>Tools offered ({@link WorkerRequest#offersTools()}) or tool history (an assistant tool call / a {@code TOOL} message)
 *     needs {@link NodeCapability#TOOL_CALLING}.</li>
 *     <li>Offered tools with {@code toolChoice} {@code REQUIRED} / {@code TOOL} also need {@link NodeCapability#TOOL_CHOICE_REQUIRED} /
 *     {@link NodeCapability#TOOL_CHOICE_NAMED}.</li>
 * </ul>
 * A format together with tools is {@link ResponseFormatGuard}'s rule ({@link NodeCapability#STRUCTURED_OUTPUT_WITH_TOOLS}); check
 * that guard first. Console uses {@link #supports} to pick Workers; a Worker that could not declare tool support (no capability
 * revision) is Console's compatibility policy, not this guard's.
 * <p>
 * OUTBOUND: the auto-configuration wraps the Worker's request / stream handlers with {@link #wrap}. DIRECT: the SDK does not own
 * the node's inference endpoints, so call {@link #check} from them (after {@link ResponseFormatGuard#check}).
 */
public final class ToolCallingGuard {

    private ToolCallingGuard() {
    }

    /** Whether the request offers tools or carries tool history - only then does it need a tool capability. */
    public static boolean usesTools(WorkerRequest request) {
        return request != null && (request.offersTools() || hasToolHistory(request));
    }

    /** Whether {@code messages} holds an earlier assistant tool call or a tool result. */
    public static boolean hasToolHistory(WorkerRequest request) {
        return request != null && request.messages() != null && request.messages().stream()
                .anyMatch(message -> message != null && (message.role() == ChatRole.TOOL || !message.toolCalls().isEmpty()));
    }

    /** Whether a Worker declaring {@code capabilities} can serve this request's tool use. */
    public static boolean supports(WorkerRequest request, Set<NodeCapability> capabilities) {
        return refusal(request, capabilities == null ? Set.of() : capabilities) == null;
    }

    /** Does nothing for a request without tool use. */
    public static void check(WorkerRequest request, Set<NodeCapability> capabilities) {
        NodeRequestException refusal = refusal(request, capabilities == null ? Set.of() : capabilities);
        if (refusal != null) {
            throw refusal;
        }
    }

    private static NodeRequestException refusal(WorkerRequest request, Set<NodeCapability> capabilities) {
        if (!usesTools(request)) {
            return null;
        }
        if (!capabilities.contains(NodeCapability.TOOL_CALLING)) {
            return new NodeRequestException(NodeError.UNSUPPORTED_TOOL_CALLING, "This worker does not support tool calling");
        }
        ToolChoiceMode mode = request.offersTools() && request.toolChoice() != null ? request.toolChoice().mode() : null;
        if (mode == ToolChoiceMode.REQUIRED && !capabilities.contains(NodeCapability.TOOL_CHOICE_REQUIRED)
                || mode == ToolChoiceMode.TOOL && !capabilities.contains(NodeCapability.TOOL_CHOICE_NAMED)) {
            return new NodeRequestException(NodeError.UNSUPPORTED_TOOL_CHOICE, "This worker does not support tool_choice " + mode);
        }
        return null;
    }

    /** {@code handler} with {@link #check} in front when it serves {@link WorkerRequest}; any other handler unchanged. */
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
