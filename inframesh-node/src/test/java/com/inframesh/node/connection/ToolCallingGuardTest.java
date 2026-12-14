package com.inframesh.node.connection;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.ToolCall;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeCapability;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_JSON_OBJECT;
import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_WITH_TOOLS;
import static com.inframesh.node.enums.NodeCapability.TOOL_CALLING;
import static com.inframesh.node.enums.NodeCapability.TOOL_CHOICE_NAMED;
import static com.inframesh.node.enums.NodeCapability.TOOL_CHOICE_REQUIRED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolCallingGuardTest {

    private static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition("get_weather", null, JsonMapper.shared().readTree("{\"type\":\"object\"}")));
    private static final List<ChatMessage> HISTORY = List.of(ChatMessage.user("weather?"),
            ChatMessage.assistant(null, List.of(new ToolCall("call_1", "get_weather", JsonMapper.shared().readTree("{}")))),
            ChatMessage.toolResult("call_1", "sunny"));

    private static WorkerRequest request(List<ChatMessage> messages, List<ToolDefinition> tools, ToolChoice choice) {
        return new WorkerRequest(null, messages, null, tools, choice, null, null, null, null);
    }

    private static WorkerRequest request(List<ToolDefinition> tools, ToolChoice choice) {
        return request(List.of(ChatMessage.user("hi")), tools, choice);
    }

    @Test
    void requestsWithoutToolUsePassWithoutCapabilities() {
        // tools absent / empty, NONE removing the tools, and a forced choice without tools are ordinary inference.
        for (WorkerRequest plain : List.of(request(null, null), request(List.of(), null), request(List.of(), ToolChoice.REQUIRED),
                request(TOOLS, ToolChoice.NONE), request(List.of(), ToolChoice.tool("get_weather")))) {
            assertThat(ToolCallingGuard.usesTools(plain)).isFalse();
            assertThat(ToolCallingGuard.supports(plain, Set.of())).isTrue();
            ToolCallingGuard.check(plain, Set.of());
            ToolCallingGuard.check(plain, null);
        }
        ToolCallingGuard.check(null, Set.of());
    }

    @Test
    void offeredToolsNeedToolCalling() {
        assertRefused(request(TOOLS, null), Set.of(), NodeError.UNSUPPORTED_TOOL_CALLING);
        assertRefused(request(TOOLS, ToolChoice.AUTO), Set.of(), NodeError.UNSUPPORTED_TOOL_CALLING);
        ToolCallingGuard.check(request(TOOLS, null), Set.of(TOOL_CALLING));
        ToolCallingGuard.check(request(TOOLS, ToolChoice.AUTO), Set.of(TOOL_CALLING));
    }

    @Test
    void toolHistoryNeedsToolCallingEvenUnderNoneOrWithoutTools() {
        // An earlier assistant tool call or a tool result alone (final-answer turn, NONE) is tool use.
        List<ChatMessage> callOnly = HISTORY.subList(0, 2);
        List<ChatMessage> resultOnly = List.of(ChatMessage.user("x"), ChatMessage.toolResult("call_1", "sunny"));
        for (WorkerRequest history : List.of(request(HISTORY, List.of(), null), request(HISTORY, TOOLS, ToolChoice.NONE),
                request(callOnly, List.of(), null), request(resultOnly, List.of(), null))) {
            assertThat(ToolCallingGuard.hasToolHistory(history)).isTrue();
            assertRefused(history, Set.of(TOOL_CHOICE_REQUIRED, TOOL_CHOICE_NAMED), NodeError.UNSUPPORTED_TOOL_CALLING);
            ToolCallingGuard.check(history, Set.of(TOOL_CALLING));
        }
    }

    @Test
    void forcedChoicesNeedTheirOwnCapabilityOnTopOfToolCalling() {
        WorkerRequest required = request(TOOLS, ToolChoice.REQUIRED);
        WorkerRequest named = request(TOOLS, ToolChoice.tool("get_weather"));

        assertRefused(required, Set.of(TOOL_CALLING), NodeError.UNSUPPORTED_TOOL_CHOICE);
        assertRefused(required, Set.of(TOOL_CALLING, TOOL_CHOICE_NAMED), NodeError.UNSUPPORTED_TOOL_CHOICE);
        assertRefused(named, Set.of(TOOL_CALLING, TOOL_CHOICE_REQUIRED), NodeError.UNSUPPORTED_TOOL_CHOICE);
        // A forced-choice capability without TOOL_CALLING supports nothing.
        assertRefused(required, Set.of(TOOL_CHOICE_REQUIRED, TOOL_CHOICE_NAMED), NodeError.UNSUPPORTED_TOOL_CALLING);
        assertRefused(named, Set.of(TOOL_CHOICE_NAMED), NodeError.UNSUPPORTED_TOOL_CALLING);

        ToolCallingGuard.check(required, Set.of(TOOL_CALLING, TOOL_CHOICE_REQUIRED));
        ToolCallingGuard.check(named, Set.of(TOOL_CALLING, TOOL_CHOICE_NAMED));
        ToolCallingGuard.check(request(HISTORY, TOOLS, ToolChoice.REQUIRED), Set.of(TOOL_CALLING, TOOL_CHOICE_REQUIRED));
    }

    @Test
    void consoleLegacyPolicyIsToolCallingWithoutForcedChoices() {
        // A Worker that could not declare tools (no capability revision) is treated by Console as TOOL_CALLING only:
        // AUTO and history keep working, a forced choice is not sent to it.
        Set<NodeCapability> legacy = Set.of(TOOL_CALLING);
        assertThat(ToolCallingGuard.supports(request(TOOLS, ToolChoice.AUTO), legacy)).isTrue();
        assertThat(ToolCallingGuard.supports(request(HISTORY, List.of(), null), legacy)).isTrue();
        assertThat(ToolCallingGuard.supports(request(TOOLS, ToolChoice.REQUIRED), legacy)).isFalse();
        assertThat(ToolCallingGuard.supports(request(TOOLS, ToolChoice.tool("get_weather")), legacy)).isFalse();
    }

    @Test
    void formatGuardStaysFirstAndToolSupportDoesNotImplyTheCombination() {
        WorkerRequest formatWithTools = new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, TOOLS, null, null, null, null,
                ResponseFormat.jsonObject());
        Set<NodeCapability> toolsAndFormat = Set.of(TOOL_CALLING, STRUCTURED_OUTPUT_JSON_OBJECT);

        // The tool guard alone accepts it; the format guard refuses it without STRUCTURED_OUTPUT_WITH_TOOLS.
        ToolCallingGuard.check(formatWithTools, toolsAndFormat);
        assertThatThrownBy(() -> ResponseFormatGuard.check(formatWithTools, toolsAndFormat))
                .isInstanceOfSatisfying(NodeRequestException.class, e -> assertThat(e.getCode()).isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT));

        // Wrapped as the auto-configuration does (format outside): a request failing both gets the format code.
        NodeRequestHandler<WorkerRequest, String> handler = ResponseFormatGuard.wrap(
                ToolCallingGuard.wrap(NodeRequestHandler.of(WorkerRequest.class, request -> "served"), Set.of()), Set.of());
        assertThatThrownBy(() -> handler.handle(formatWithTools))
                .isInstanceOfSatisfying(NodeRequestException.class, e -> assertThat(e.getCode()).isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT));

        // With the combination declared but not TOOL_CALLING, the tool guard still refuses.
        Set<NodeCapability> combinationOnly = Set.of(STRUCTURED_OUTPUT_JSON_OBJECT, STRUCTURED_OUTPUT_WITH_TOOLS);
        ResponseFormatGuard.check(formatWithTools, combinationOnly);
        assertRefused(formatWithTools, combinationOnly, NodeError.UNSUPPORTED_TOOL_CALLING);
    }

    @Test
    void wrapChecksBeforeTheWorkerHandlerRunsAndLeavesOtherHandlersAlone() {
        AtomicInteger calls = new AtomicInteger();
        NodeRequestHandler<WorkerRequest, String> handler = ToolCallingGuard.wrap(
                NodeRequestHandler.of(WorkerRequest.class, request -> "served " + calls.incrementAndGet()), Set.of());
        assertThat(handler.requestType()).isEqualTo(WorkerRequest.class);
        assertThat(handler.handle(request(null, null))).isEqualTo("served 1");
        assertThatThrownBy(() -> handler.handle(request(TOOLS, null))).isInstanceOf(NodeRequestException.class);
        assertThat(calls).hasValue(1);

        AtomicInteger streams = new AtomicInteger();
        NodeStreamRequestHandler<WorkerRequest, String> stream = ToolCallingGuard.wrap(
                NodeStreamRequestHandler.of(WorkerRequest.class, request -> Flux.just("chunk " + streams.incrementAndGet())), Set.of(TOOL_CALLING));
        assertThatThrownBy(() -> stream.handle(request(TOOLS, ToolChoice.REQUIRED)))
                .isInstanceOfSatisfying(NodeRequestException.class, e -> assertThat(e.getCode()).isEqualTo(NodeError.UNSUPPORTED_TOOL_CHOICE));
        assertThat(streams).hasValue(0);

        NodeRequestHandler<RoutingRequest, String> router = NodeRequestHandler.of(RoutingRequest.class, request -> "routed");
        assertThat(ToolCallingGuard.wrap(router, Set.of())).isSameAs(router);
        assertThat(ToolCallingGuard.wrap((NodeRequestHandler<WorkerRequest, String>) null, Set.of())).isNull();
    }

    private static void assertRefused(WorkerRequest request, Set<NodeCapability> capabilities, String code) {
        assertThat(ToolCallingGuard.supports(request, capabilities)).isFalse();
        assertThatThrownBy(() -> ToolCallingGuard.check(request, capabilities))
                .isInstanceOfSatisfying(NodeRequestException.class, e -> assertThat(e.getCode()).isEqualTo(code));
    }
}
