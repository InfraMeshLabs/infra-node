package com.inframesh.node.dto.router;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatOptions;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.enums.DataRoutingPolicy;

import java.util.List;
import java.util.UUID;

public record RoutingRequest(
        /**
         * Propagated from Console so a Router can preserve request context
         * across the boundary. Console — not Router — owns Session Affinity;
         * a Router is not required to use this value. Null when no session
         * is associated with the request.
         */
        String sessionId,

        List<ChatMessage> messages,
        ChatOptions options,
        RoutingHints routing,
        List<ToolDefinition> tools,
        ToolChoice toolChoice,
        List<WorkerCandidate> workers,

        /**
         * Console-authenticated identity of the caller, resolved from the
         * Member API Key — never taken from client input. Stable across
         * sessions, so a Router may use it to look up long-term state in its
         * own store; {@code sessionId} must not be used for that on its own.
         * Identifiers only, not credentials. Null when unknown (an older
         * Console, or a caller with no Team Member).
         */
        UUID teamUuid,
        UUID memberUuid,

        /**
         * The Team's data routing policy, from Console's Team settings - never
         * from client input. Missing/null (an older Console) is read as
         * {@link DataRoutingPolicy#AUTO}. {@code routing.privateData=true}
         * still restricts to LOCAL-only Workers under every policy.
         */
        DataRoutingPolicy dataRoutingPolicy,
        /**
         * The output format the client asked for - the same {@link ResponseFormat} the selected Worker receives.
         * A {@code JSON_SCHEMA} carries the schema, which is request data too (property names, descriptions, enum
         * values): a Router that judges sensitivity under {@code AUTO} must judge it as well, and declares that it
         * does with {@link com.inframesh.node.enums.NodeCapability#ROUTING_RESPONSE_SCHEMA_SENSITIVITY}. Absent / null
         * on requests without a format and from an older Console. A Router on an older SDK ignores this field.
         */
        ResponseFormat responseFormat,
        /**
         * Remaining time budget of the whole request in milliseconds when Console sends this routing call (0.1.15) - the
         * Router should decide within it. Null when unknown (an older Console). Zero or negative means already expired: do
         * not route. Same rules as {@code WorkerRequest.timeoutMillis}; over OUTBOUND the SDK enforces it.
         */
        Long timeoutMillis
) {

    public RoutingRequest {
        tools = tools == null ? List.of() : List.copyOf(tools);
        workers = workers == null ? List.of() : List.copyOf(workers);
        dataRoutingPolicy = dataRoutingPolicy == null ? DataRoutingPolicy.AUTO : dataRoutingPolicy;
    }

    /** The canonical constructor up to 0.1.14 (and of the first v0.1.15 tag), before {@code timeoutMillis}; kept for source / binary compatibility. */
    public RoutingRequest(String sessionId, List<ChatMessage> messages, ChatOptions options, RoutingHints routing,
                          List<ToolDefinition> tools, ToolChoice toolChoice, List<WorkerCandidate> workers,
                          UUID teamUuid, UUID memberUuid, DataRoutingPolicy dataRoutingPolicy, ResponseFormat responseFormat) {
        this(sessionId, messages, options, routing, tools, toolChoice, workers, teamUuid, memberUuid, dataRoutingPolicy, responseFormat, null);
    }

    public RoutingRequest(String sessionId, List<ChatMessage> messages, ChatOptions options, RoutingHints routing,
                          List<ToolDefinition> tools, ToolChoice toolChoice, List<WorkerCandidate> workers,
                          UUID teamUuid, UUID memberUuid, DataRoutingPolicy dataRoutingPolicy) {
        this(sessionId, messages, options, routing, tools, toolChoice, workers, teamUuid, memberUuid, dataRoutingPolicy, null);
    }

    public RoutingRequest(String sessionId, List<ChatMessage> messages, ChatOptions options, RoutingHints routing,
                          List<ToolDefinition> tools, ToolChoice toolChoice, List<WorkerCandidate> workers,
                          UUID teamUuid, UUID memberUuid) {
        this(sessionId, messages, options, routing, tools, toolChoice, workers, teamUuid, memberUuid, null);
    }

    public RoutingRequest(String sessionId, List<ChatMessage> messages, ChatOptions options, RoutingHints routing,
                          List<ToolDefinition> tools, ToolChoice toolChoice, List<WorkerCandidate> workers) {
        this(sessionId, messages, options, routing, tools, toolChoice, workers, null, null);
    }

    public RoutingRequest(List<ChatMessage> messages, ChatOptions options, RoutingHints routing) {
        this(null, messages, options, routing, List.of(), null, List.of());
    }

    public RoutingRequest(List<ChatMessage> messages, ChatOptions options, RoutingHints routing, List<WorkerCandidate> workers) {
        this(null, messages, options, routing, List.of(), null, workers);
    }

    /** @deprecated kept for code written against 0.1.14 - use the constructor that also takes the session id and the workers. */
    @Deprecated(since = "0.1.15", forRemoval = true)
    public RoutingRequest(List<ChatMessage> messages, ChatOptions options, RoutingHints routing, List<ToolDefinition> tools, ToolChoice toolChoice) {
        this(null, messages, options, routing, tools, toolChoice, List.of());
    }
}
