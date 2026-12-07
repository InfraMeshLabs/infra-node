package com.inframesh.node.connection;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_JSON_OBJECT;
import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_JSON_SCHEMA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResponseFormatGuardTest {

    private static WorkerRequest request(ResponseFormat format) {
        return new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, List.of(), null, null, null, null, format);
    }

    private static ResponseFormat schema(boolean strict) {
        return ResponseFormat.jsonSchema("answer", JsonMapper.shared().readTree("{\"type\":\"object\"}"), strict);
    }

    @Test
    void requestsWithoutFormatPassWithoutCapabilities() {
        ResponseFormatGuard.check(request(null), Set.of());
        ResponseFormatGuard.check(request(new ResponseFormat(ResponseFormat.Type.TEXT, null)), Set.of());
    }

    @Test
    void undeclaredFormatsAreRefusedWithTheirOwnCode() {
        // Capability not set (default), JSON object only, schema without strict.
        assertRefused(request(ResponseFormat.jsonObject()), Set.of(), "JSON_OBJECT");
        assertRefused(request(schema(false)), Set.of(STRUCTURED_OUTPUT_JSON_OBJECT), "JSON_SCHEMA");
        assertRefused(request(schema(true)), Set.of(STRUCTURED_OUTPUT_JSON_SCHEMA), "(strict)");

        ResponseFormatGuard.check(request(ResponseFormat.jsonObject()), Set.of(STRUCTURED_OUTPUT_JSON_OBJECT));
        ResponseFormatGuard.check(request(schema(false)), Set.of(STRUCTURED_OUTPUT_JSON_SCHEMA));
    }

    @Test
    void brokenFormatsAreRefusedEvenWhenDeclared() {
        assertRefused(request(ResponseFormat.jsonSchema("bad name", JsonMapper.shared().readTree("{}"), false)),
                Set.of(STRUCTURED_OUTPUT_JSON_SCHEMA), "name");
        assertRefused(request(new ResponseFormat(null, null)), Set.of(STRUCTURED_OUTPUT_JSON_SCHEMA), "type");
    }

    @Test
    void wrapChecksBeforeTheWorkerHandlerRuns() {
        AtomicInteger calls = new AtomicInteger();
        NodeRequestHandler<WorkerRequest, String> handler = ResponseFormatGuard.wrap(
                NodeRequestHandler.of(WorkerRequest.class, request -> "served " + calls.incrementAndGet()), Set.of());

        assertThat(handler.requestType()).isEqualTo(WorkerRequest.class);
        assertThat(handler.handle(request(null))).isEqualTo("served 1");
        assertThatThrownBy(() -> handler.handle(request(ResponseFormat.jsonObject()))).isInstanceOf(NodeRequestException.class);
        assertThat(calls).hasValue(1);

        NodeStreamRequestHandler<WorkerRequest, String> stream = ResponseFormatGuard.wrap(
                NodeStreamRequestHandler.of(WorkerRequest.class, request -> Flux.just("chunk " + calls.incrementAndGet())), Set.of());
        assertThat(Flux.from(stream.handle(request(null))).blockLast()).isEqualTo("chunk 2");
        assertThatThrownBy(() -> stream.handle(request(schema(false)))).isInstanceOf(NodeRequestException.class);
        assertThat(calls).hasValue(2);
    }

    @Test
    void nonWorkerHandlersAreLeftAsTheyAre() {
        NodeRequestHandler<String, String> router = NodeRequestHandler.of(String.class, request -> request);
        NodeStreamRequestHandler<String, String> stream = NodeStreamRequestHandler.of(String.class, Flux::just);

        assertThat(ResponseFormatGuard.wrap(router, Set.of())).isSameAs(router);
        assertThat(ResponseFormatGuard.wrap(stream, Set.of())).isSameAs(stream);
        assertThat(ResponseFormatGuard.wrap((NodeRequestHandler<?, ?>) null, Set.of())).isNull();
    }

    private static void assertRefused(WorkerRequest request, Set<com.inframesh.node.enums.NodeCapability> capabilities, String reason) {
        assertThatThrownBy(() -> ResponseFormatGuard.check(request, capabilities))
                .isInstanceOfSatisfying(NodeRequestException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT);
                    assertThat(e.getMessage()).contains(reason);
                });
    }

    // ---------------------------------------------------------------- 0.1.9: tools combination, Router schema

    private static final java.util.List<com.inframesh.node.dto.ToolDefinition> TOOLS =
            java.util.List.of(new com.inframesh.node.dto.ToolDefinition("get_weather", "weather", JsonMapper.shared().readTree("{\"type\":\"object\"}")));

    private static WorkerRequest withTools(ResponseFormat format, com.inframesh.node.dto.ToolChoice toolChoice) {
        return new WorkerRequest(null, java.util.List.of(ChatMessage.user("hi")), null, TOOLS, toolChoice, null, null, null, format);
    }

    @Test
    void aFormatOfferedWithToolsNeedsTheToolsCapability() {
        Set<com.inframesh.node.enums.NodeCapability> objectOnly = Set.of(STRUCTURED_OUTPUT_JSON_OBJECT);
        Set<com.inframesh.node.enums.NodeCapability> objectWithTools = Set.of(STRUCTURED_OUTPUT_JSON_OBJECT, com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_WITH_TOOLS);

        assertRefused(withTools(ResponseFormat.jsonObject(), com.inframesh.node.dto.ToolChoice.AUTO), objectOnly, "together with tools");
        assertRefused(withTools(ResponseFormat.jsonObject(), null), objectOnly, "together with tools");
        assertThat(ResponseFormatGuard.supports(withTools(ResponseFormat.jsonObject(), com.inframesh.node.dto.ToolChoice.REQUIRED), objectOnly)).isFalse();

        ResponseFormatGuard.check(withTools(ResponseFormat.jsonObject(), com.inframesh.node.dto.ToolChoice.AUTO), objectWithTools);
        assertThat(ResponseFormatGuard.supports(withTools(ResponseFormat.jsonObject(), com.inframesh.node.dto.ToolChoice.AUTO), objectWithTools)).isTrue();
        // WITH_TOOLS adds no format.
        assertRefused(withTools(schema(false), com.inframesh.node.dto.ToolChoice.AUTO), objectWithTools, "JSON_SCHEMA");
    }

    @Test
    void toolChoiceNoneOrEarlierToolTurnsAreNotAToolOffer() {
        Set<com.inframesh.node.enums.NodeCapability> objectOnly = Set.of(STRUCTURED_OUTPUT_JSON_OBJECT);
        ResponseFormatGuard.check(withTools(ResponseFormat.jsonObject(), com.inframesh.node.dto.ToolChoice.NONE), objectOnly);

        WorkerRequest history = new WorkerRequest(null, java.util.List.of(ChatMessage.user("hi"),
                new ChatMessage(com.inframesh.node.enums.ChatRole.TOOL, "{\"t\":1}", null, "call_1")), null, java.util.List.of(), null, null, null, null,
                ResponseFormat.jsonObject());
        assertThat(history.offersTools()).isFalse();
        ResponseFormatGuard.check(history, objectOnly);

        // Plain / TEXT requests with tools are untouched.
        ResponseFormatGuard.check(withTools(null, com.inframesh.node.dto.ToolChoice.AUTO), Set.of());
        assertThat(ResponseFormatGuard.supports(withTools(new ResponseFormat(ResponseFormat.Type.TEXT, null), com.inframesh.node.dto.ToolChoice.AUTO), Set.of())).isTrue();
    }

    private static com.inframesh.node.dto.router.RoutingRequest routing(ResponseFormat format) {
        return new com.inframesh.node.dto.router.RoutingRequest(null, java.util.List.of(ChatMessage.user("hi")), null, null, null, null,
                java.util.List.of(), null, null, null, format);
    }

    @Test
    void aRouterRefusesASchemaItDoesNotJudge() {
        ResponseFormatGuard.check(routing(null), Set.of());
        ResponseFormatGuard.check(routing(ResponseFormat.jsonObject()), Set.of());
        assertThatThrownBy(() -> ResponseFormatGuard.check(routing(schema(false)), Set.of()))
                .isInstanceOf(NodeRequestException.class).hasMessageContaining("sensitivity");
        ResponseFormatGuard.check(routing(schema(true)), Set.of(com.inframesh.node.enums.NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY));
        assertThatThrownBy(() -> ResponseFormatGuard.check(routing(ResponseFormat.jsonSchema("bad name", JsonMapper.shared().readTree("{}"), false)),
                Set.of(com.inframesh.node.enums.NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY))).isInstanceOf(NodeRequestException.class);
    }

    @Test
    void wrapChecksBeforeTheRouterHandlerRuns() {
        AtomicInteger calls = new AtomicInteger();
        NodeRequestHandler<com.inframesh.node.dto.router.RoutingRequest, String> handler = ResponseFormatGuard.wrap(
                NodeRequestHandler.of(com.inframesh.node.dto.router.RoutingRequest.class, request -> "routed " + calls.incrementAndGet()), Set.of());

        assertThatThrownBy(() -> handler.handle(routing(schema(false)))).isInstanceOf(NodeRequestException.class);
        assertThat(calls).hasValue(0);
        assertThat(handler.handle(routing(null))).isEqualTo("routed 1");
    }

    @Test
    void newCapabilityNamesAndEndpoints() {
        assertThat(com.inframesh.node.enums.NodeCapability.parse(java.util.List.of("STRUCTURED_OUTPUT_WITH_TOOLS", "DIRECT_PROTOCOL_V2", "FROM_A_NEWER_SDK")))
                .containsExactlyInAnyOrder(com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_WITH_TOOLS, com.inframesh.node.enums.NodeCapability.DIRECT_PROTOCOL_V2);
        assertThat(java.util.List.of(com.inframesh.node.controller.NodeEndpoints.INVOKE_V2, com.inframesh.node.controller.NodeEndpoints.STREAM_V2,
                com.inframesh.node.controller.NodeEndpoints.ROUTE_V2, com.inframesh.node.controller.NodeEndpoints.INVOKE,
                com.inframesh.node.controller.NodeEndpoints.HEALTH))
                .containsExactly("/api/v2/invoke", "/api/v2/stream", "/api/v2/route", "/api/v1/invoke", "/api/v1/health");
    }
}
