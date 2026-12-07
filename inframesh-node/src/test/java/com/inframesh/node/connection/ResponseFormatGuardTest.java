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
}
