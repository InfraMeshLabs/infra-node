package com.inframesh.node.connection;

import com.inframesh.node.autoconfigure.NodeAutoConfiguration;
import com.inframesh.node.autoconfigure.OutboundNodeConnectionAutoConfiguration;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.RoutingResponse;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.FinishReason;
import com.inframesh.node.enums.NodeMessageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OUTBOUND Worker wired by the auto-configuration against a real socket: HEALTH carries the declared capabilities
 * ({@code infra.node.capabilities}), and a REQUEST / STREAM_REQUEST whose responseFormat is not declared is answered
 * with ERROR / STREAM_ERROR {@code UNSUPPORTED_RESPONSE_FORMAT} without reaching the Worker's handler.
 */
class StructuredOutputOutboundTest {

    private static final UUID NODE = UUID.fromString("1b4e28ba-2fa1-11d2-883f-0016d3cca427");

    private FakeConsoleServer server;
    private final AtomicInteger invokes = new AtomicInteger();
    private final AtomicInteger streams = new AtomicInteger();

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    private ApplicationContextRunner worker(String... capabilities) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class, OutboundNodeConnectionAutoConfiguration.class))
                .withPropertyValues(
                        "inframesh.node.connection-mode=OUTBOUND",
                        "inframesh.node.console-url=" + server.baseUrl(),
                        "inframesh.node.node-id=" + NODE,
                        "inframesh.node.credential=test-credential",
                        "inframesh.node.outbound.health-interval=200ms")
                .withPropertyValues(capabilities.length == 0 ? new String[0] : new String[]{"infra.node.capabilities=" + String.join(",", capabilities)})
                .withBean(NodeRequestHandler.class, () -> NodeRequestHandler.of(WorkerRequest.class, request -> {
                    invokes.incrementAndGet();
                    return new ChatResponse("ok", List.of(), FinishReason.STOP, null);
                }))
                .withBean(NodeStreamRequestHandler.class, () -> NodeStreamRequestHandler.of(WorkerRequest.class, request -> {
                    streams.incrementAndGet();
                    return Flux.just(new ChatStreamResponse("ok"));
                }));
    }

    @Test
    void declaredCapabilityIsReportedAndServedOthersAreRefused() throws Exception {
        server = new FakeConsoleServer();
        worker("STRUCTURED_OUTPUT_JSON_OBJECT").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(awaitFrame("\"type\":\"HEALTH\"")).contains("\"capabilities\":[\"STRUCTURED_OUTPUT_JSON_OBJECT\",\"OUTBOUND_WORKER_REQUEST_STATUS\"]");

            server.sendTextFrame(frame(NodeMessageType.REQUEST, "plain", null));
            assertThat(awaitFrame("\"requestId\":\"plain\"")).contains("\"type\":\"RESPONSE\"");

            server.sendTextFrame(frame(NodeMessageType.REQUEST, "object", ResponseFormat.jsonObject()));
            assertThat(awaitFrame("\"requestId\":\"object\"")).contains("\"type\":\"RESPONSE\"");

            server.sendTextFrame(frame(NodeMessageType.REQUEST, "schema", schema()));
            assertThat(awaitFrame("\"requestId\":\"schema\"")).contains("\"type\":\"ERROR\"").contains("\"code\":\"UNSUPPORTED_RESPONSE_FORMAT\"");

            server.sendTextFrame(frame(NodeMessageType.STREAM_REQUEST, "stream-schema", schema()));
            assertThat(awaitFrame("\"requestId\":\"stream-schema\"")).contains("\"type\":\"STREAM_ERROR\"").contains("\"code\":\"UNSUPPORTED_RESPONSE_FORMAT\"");

            server.sendTextFrame(frame(NodeMessageType.STREAM_REQUEST, "stream-plain", null));
            assertThat(awaitFrame("\"requestId\":\"stream-plain\"")).contains("\"type\":\"STREAM_CHUNK\"");

            assertThat(invokes).hasValue(2);
            assertThat(streams).hasValue(1);
        });
    }

    @Test
    void withoutCapabilitiesNothingIsReportedAndEveryFormatIsRefused() throws Exception {
        server = new FakeConsoleServer();
        worker().run(context -> {
            assertThat(awaitFrame("\"type\":\"HEALTH\"")).contains("\"capabilities\":[\"OUTBOUND_WORKER_REQUEST_STATUS\"]");

            server.sendTextFrame(frame(NodeMessageType.REQUEST, "object", ResponseFormat.jsonObject()));
            assertThat(awaitFrame("\"requestId\":\"object\"")).contains("\"code\":\"UNSUPPORTED_RESPONSE_FORMAT\"");
            assertThat(invokes).hasValue(0);
        });
    }

    // A Router: HEALTH reports its capability, and its RoutingRequest handler is never wrapped - a RoutingRequest with a
    // schema still reaches it (judging the schema is the Router's job; Console decides what an undeclared Router may do).
    @Test
    void routerReportsSchemaSensitivityAndStillReceivesFormats() throws Exception {
        server = new FakeConsoleServer();
        AtomicInteger routed = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<ResponseFormat> seen = new java.util.concurrent.atomic.AtomicReference<>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class, OutboundNodeConnectionAutoConfiguration.class))
                .withPropertyValues(
                        "inframesh.node.connection-mode=OUTBOUND",
                        "inframesh.node.console-url=" + server.baseUrl(),
                        "inframesh.node.node-id=" + NODE,
                        "inframesh.node.credential=test-credential",
                        "inframesh.node.outbound.health-interval=200ms",
                        "infra.node.capabilities=ROUTING_RESPONSE_SCHEMA_SENSITIVITY")
                .withBean(NodeRequestHandler.class, () -> NodeRequestHandler.of(RoutingRequest.class, request -> {
                    routed.incrementAndGet();
                    seen.set(request.responseFormat());
                    return new RoutingResponse(7L);
                }))
                .run(context -> {
                    assertThat(awaitFrame("\"type\":\"HEALTH\"")).contains("\"capabilities\":[\"ROUTING_RESPONSE_SCHEMA_SENSITIVITY\"]");

                    server.sendTextFrame(JsonMapper.shared().writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST, NODE, "route",
                            new RoutingRequest(null, List.of(ChatMessage.user("hi")), null, null, List.of(), null, List.of(), null, null, null, schema()))));
                    assertThat(awaitFrame("\"requestId\":\"route\"")).contains("\"type\":\"RESPONSE\"");
                    assertThat(routed).hasValue(1);
                    assertThat(seen.get()).isEqualTo(schema());
                });
    }

    private static ResponseFormat schema() {
        return ResponseFormat.jsonSchema("answer", JsonMapper.shared().readTree("{\"type\":\"object\"}"), false);
    }

    private static String frame(NodeMessageType type, String requestId, ResponseFormat format) {
        return JsonMapper.shared().writeValueAsString(NodeEnvelope.create(type, NODE, requestId,
                new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, List.of(), null, null, null, null, format)));
    }

    private String awaitFrame(String needle) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            String frame = server.awaitTextFrame(1);
            if (frame != null && frame.contains(needle)) {
                return frame;
            }
        }
        throw new AssertionError("Timed out waiting for a frame containing: " + needle);
    }
}
