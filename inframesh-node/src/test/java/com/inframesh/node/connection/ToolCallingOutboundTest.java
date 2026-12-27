package com.inframesh.node.connection;

import com.inframesh.node.autoconfigure.NodeAutoConfiguration;
import com.inframesh.node.autoconfigure.OutboundNodeConnectionAutoConfiguration;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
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
 * OUTBOUND Worker wired by the auto-configuration against a real socket: HEALTH carries capabilityRevision 2 with the declared
 * tool capabilities, and tool use the Worker does not declare is answered with ERROR / STREAM_ERROR before its handler runs.
 */
class ToolCallingOutboundTest {

    private static final UUID NODE = UUID.fromString("1b4e28ba-2fa1-11d2-883f-0016d3cca427");
    private static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition("get_weather", null, JsonMapper.shared().readTree("{\"type\":\"object\"}")));

    private FakeConsoleServer server;
    private final AtomicInteger invokes = new AtomicInteger();
    private final AtomicInteger streams = new AtomicInteger();

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    private ApplicationContextRunner node(String capabilities) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class, OutboundNodeConnectionAutoConfiguration.class))
                .withPropertyValues(
                        "inframesh.node.connection-mode=OUTBOUND",
                        "inframesh.node.console-url=" + server.baseUrl(),
                        "inframesh.node.node-id=" + NODE,
                        "inframesh.node.credential=test-credential",
                        "inframesh.node.outbound.health-interval=200ms")
                .withPropertyValues(capabilities == null ? new String[0] : new String[]{"infra.node.capabilities=" + capabilities});
    }

    private ApplicationContextRunner worker(String capabilities) {
        return node(capabilities)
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
    void undeclaredWorkerReportsRevisionAndRefusesEveryToolUse() throws Exception {
        server = new FakeConsoleServer();
        worker(null).run(context -> {
            assertThat(awaitFrame("\"type\":\"HEALTH\"")).contains("\"capabilities\":[\"OUTBOUND_WORKER_REQUEST_STATUS\"]").contains("\"capabilityRevision\":2");

            send(NodeMessageType.REQUEST, "plain", List.of(), null, null);
            assertThat(awaitFrame("\"requestId\":\"plain\"")).contains("\"type\":\"RESPONSE\"");
            send(NodeMessageType.REQUEST, "none", TOOLS, ToolChoice.NONE, null);
            assertThat(awaitFrame("\"requestId\":\"none\"")).contains("\"type\":\"RESPONSE\"");

            send(NodeMessageType.REQUEST, "auto", TOOLS, ToolChoice.AUTO, null);
            assertThat(awaitFrame("\"requestId\":\"auto\"")).contains("\"type\":\"ERROR\"").contains("\"code\":\"UNSUPPORTED_TOOL_CALLING\"");
            send(NodeMessageType.STREAM_REQUEST, "stream-auto", TOOLS, null, null);
            assertThat(awaitFrame("\"requestId\":\"stream-auto\"")).contains("\"type\":\"STREAM_ERROR\"").contains("\"code\":\"UNSUPPORTED_TOOL_CALLING\"");

            assertThat(invokes).hasValue(2);
            assertThat(streams).hasValue(0);
        });
    }

    @Test
    void declaredToolCallingIsServedAndForcedChoicesNeedTheirCapability() throws Exception {
        server = new FakeConsoleServer();
        worker("TOOL_CALLING,TOOL_CHOICE_REQUIRED").run(context -> {
            assertThat(awaitFrame("\"type\":\"HEALTH\"")).contains("\"capabilities\":[\"TOOL_CALLING\",\"TOOL_CHOICE_REQUIRED\",\"OUTBOUND_WORKER_REQUEST_STATUS\"]")
                    .contains("\"capabilityRevision\":2");

            send(NodeMessageType.REQUEST, "auto", TOOLS, ToolChoice.AUTO, null);
            assertThat(awaitFrame("\"requestId\":\"auto\"")).contains("\"type\":\"RESPONSE\"");
            send(NodeMessageType.STREAM_REQUEST, "stream-required", TOOLS, ToolChoice.REQUIRED, null);
            assertThat(awaitFrame("\"requestId\":\"stream-required\"")).contains("\"type\":\"STREAM_CHUNK\"");

            send(NodeMessageType.REQUEST, "named", TOOLS, ToolChoice.tool("get_weather"), null);
            assertThat(awaitFrame("\"requestId\":\"named\"")).contains("\"type\":\"ERROR\"").contains("\"code\":\"UNSUPPORTED_TOOL_CHOICE\"");
            send(NodeMessageType.STREAM_REQUEST, "stream-named", TOOLS, ToolChoice.tool("get_weather"), null);
            assertThat(awaitFrame("\"requestId\":\"stream-named\"")).contains("\"type\":\"STREAM_ERROR\"").contains("\"code\":\"UNSUPPORTED_TOOL_CHOICE\"");

            // Format together with tools: the format guard answers first, even though the tool part is declared.
            send(NodeMessageType.REQUEST, "format-tools", TOOLS, ToolChoice.AUTO, ResponseFormat.jsonObject());
            assertThat(awaitFrame("\"requestId\":\"format-tools\"")).contains("\"code\":\"UNSUPPORTED_RESPONSE_FORMAT\"");

            assertThat(invokes).hasValue(1);
            assertThat(streams).hasValue(1);
        });
    }

    // A Router handler is not a Worker handler: tools in a RoutingRequest still reach it.
    @Test
    void routerHandlerIsNotGuardedForTools() throws Exception {
        server = new FakeConsoleServer();
        AtomicInteger routed = new AtomicInteger();
        node(null)
                .withBean(NodeRequestHandler.class, () -> NodeRequestHandler.of(RoutingRequest.class, request -> {
                    routed.incrementAndGet();
                    return new RoutingResponse(7L);
                }))
                .run(context -> {
                    assertThat(awaitFrame("\"type\":\"HEALTH\"")).contains("\"capabilityRevision\":2");
                    server.sendTextFrame(JsonMapper.shared().writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST, NODE, "route",
                            new RoutingRequest(null, List.of(ChatMessage.user("hi")), null, null, TOOLS, ToolChoice.REQUIRED, List.of(), null, null, null, null))));
                    assertThat(awaitFrame("\"requestId\":\"route\"")).contains("\"type\":\"RESPONSE\"");
                    assertThat(routed).hasValue(1);
                });
    }

    private void send(NodeMessageType type, String requestId, List<ToolDefinition> tools, ToolChoice choice, ResponseFormat format) throws java.io.IOException {
        server.sendTextFrame(JsonMapper.shared().writeValueAsString(NodeEnvelope.create(type, NODE, requestId,
                new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, tools, choice, null, null, null, format))));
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
