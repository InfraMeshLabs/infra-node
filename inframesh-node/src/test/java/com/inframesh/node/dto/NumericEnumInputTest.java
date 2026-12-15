package com.inframesh.node.dto;

import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.registration.NodeRegistrationRequest;
import com.inframesh.node.dto.router.DirectRouteCancelResponse;
import com.inframesh.node.dto.router.ModelInfo;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.ChatRole;
import com.inframesh.node.enums.DataRoutingPolicy;
import com.inframesh.node.enums.ExecutionLocation;
import com.inframesh.node.enums.FinishReason;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.NodeConnectionMode;
import com.inframesh.node.enums.NodeConnectionState;
import com.inframesh.node.enums.NodeMessageType;
import com.inframesh.node.enums.NodeStatus;
import com.inframesh.node.enums.NodeType;
import com.inframesh.node.enums.ToolChoiceMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AU-14 (0.1.15): SDK wire enums are read by name only. A JSON number, a numeric string, a negative or an out-of-range number is
 * rejected - also on fields that read unknown names as null, so a number never becomes null or a more permissive value. Names,
 * unknown names, null and missing fields behave as before (UnknownEnumValueTest). Checked with the SDK's own mapper
 * (JsonMapper.shared()), a default JsonMapper and a mapper with application-wide lenient enum settings (the application's
 * settings are not changed - only the SDK enums are strict).
 */
@DisplayName("AU-14 numeric enum input is rejected on every SDK wire enum - names / null / unknown policy unchanged")
class NumericEnumInputTest {

    private static final List<String> NUMBERS = List.of("0", "1", "-1", "99", "1.0", "\"0\"", "\"1\"", "\"-1\"", "\"99\"", "\" 1 \"", "\"+1\"");

    private static final List<JsonMapper> MAPPERS = List.of(
            JsonMapper.shared(),
            JsonMapper.builder().build(),
            // an application that is lenient for its own enums - the SDK enums stay strict
            JsonMapper.builder().enable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL).disable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build());

    private record Field(String name, String jsonTemplate, Class<?> type, Function<Object, Object> read, Object expectedForName, String name0) {
    }

    // jsonTemplate: %s = the field's JSON value
    private static final List<Field> FIELDS = List.of(
            new Field("ChatMessage.role (request, strict)", "{\"messages\":[{\"role\":%s,\"content\":\"x\"}]}", WorkerRequest.class,
                    v -> ((WorkerRequest) v).messages().get(0).role(), ChatRole.USER, "\"USER\""),
            new Field("RoutingRequest.dataRoutingPolicy (security, strict)", "{\"messages\":[],\"dataRoutingPolicy\":%s}", RoutingRequest.class,
                    v -> ((RoutingRequest) v).dataRoutingPolicy(), DataRoutingPolicy.INTERNAL_ONLY, "\"INTERNAL_ONLY\""),
            new Field("NodeRegistrationRequest.nodeType (strict)", "{\"registrationToken\":\"t\",\"name\":\"n\",\"nodeType\":%s}", NodeRegistrationRequest.class,
                    v -> ((NodeRegistrationRequest) v).nodeType(), NodeType.WORKER, "\"WORKER\""),
            new Field("ResponseFormat.type (request, strict)", "{\"messages\":[],\"responseFormat\":{\"type\":%s}}", WorkerRequest.class,
                    v -> ((WorkerRequest) v).responseFormat().type(), ResponseFormat.Type.JSON_OBJECT, "\"JSON_OBJECT\""),
            new Field("ChatResponse.finishReason (reply, unknown = null)", "{\"message\":\"hi\",\"finishReason\":%s}", ChatResponse.class,
                    v -> ((ChatResponse) v).finishReason(), FinishReason.STOP, "\"STOP\""),
            new Field("ChatStreamResponse.finishReason (reply, unknown = null)", "{\"content\":\"a\",\"finishReason\":%s}", ChatStreamResponse.class,
                    v -> ((ChatStreamResponse) v).finishReason(), FinishReason.ERROR, "\"ERROR\""),
            new Field("NodeHealthResponse.status (status, unknown = null)", "{\"status\":%s}", NodeHealthResponse.class,
                    v -> ((NodeHealthResponse) v).status(), NodeStatus.UP, "\"UP\""),
            new Field("ModelInfo.executionLocation (fail-closed, unknown = null)", "{\"modelName\":\"m\",\"executionLocation\":%s}", ModelInfo.class,
                    v -> ((ModelInfo) v).executionLocation(), ExecutionLocation.LOCAL, "\"LOCAL\""),
            new Field("ToolChoice.mode (request, strict)", "{\"messages\":[],\"toolChoice\":{\"mode\":%s}}", WorkerRequest.class,
                    v -> ((WorkerRequest) v).toolChoice().mode(), ToolChoiceMode.REQUIRED, "\"REQUIRED\""),
            new Field("NodeEnvelope.type (envelope)", "{\"type\":%s}", NodeEnvelope.class,
                    v -> ((NodeEnvelope<?>) v).type(), NodeMessageType.HEALTH, "\"HEALTH\""),
            new Field("DirectRouteCancelResponse.status", "{\"status\":%s}", DirectRouteCancelResponse.class,
                    v -> ((DirectRouteCancelResponse) v).status(), DirectRouteCancelResponse.Status.values()[0],
                    "\"" + DirectRouteCancelResponse.Status.values()[0].name() + "\""));

    @Test
    @DisplayName("every field x every mapper: numbers / numeric strings / negative / out of range are MismatchedInputException; the name reads as before")
    void numbersAreRejected_namesUnchanged() {
        for (JsonMapper mapper : MAPPERS) {
            for (Field field : FIELDS) {
                assertThat(field.read().apply(mapper.readValue(field.jsonTemplate().formatted(field.name0()), field.type())))
                        .as(field.name()).isEqualTo(field.expectedForName());
                for (String number : NUMBERS) {
                    String json = field.jsonTemplate().formatted(number);
                    assertThatThrownBy(() -> mapper.readValue(json, field.type())).as(field.name() + " <- " + number)
                            .isInstanceOf(MismatchedInputException.class);
                }
            }
        }
    }

    // Enums without a wire DTO field (capabilities travel as strings; connection mode / state are local) - read directly.
    @Test
    @DisplayName("enums read directly (no DTO field): NodeCapability / NodeConnectionMode / NodeConnectionState - numbers rejected, names read")
    void directlyReadEnums_rejectNumbers() {
        for (JsonMapper mapper : MAPPERS) {
            for (Class<? extends Enum<?>> type : List.<Class<? extends Enum<?>>>of(NodeCapability.class, NodeConnectionMode.class, NodeConnectionState.class)) {
                Enum<?> first = type.getEnumConstants()[0];
                assertThat(mapper.readValue("\"" + first.name() + "\"", type)).as(type.getSimpleName()).isEqualTo(first);
                for (String number : NUMBERS) {
                    assertThatThrownBy(() -> mapper.readValue(number, type)).as(type.getSimpleName() + " <- " + number)
                            .isInstanceOf(MismatchedInputException.class);
                }
            }
        }
    }

    @Test
    @DisplayName("null / missing / unknown names keep the field policy: lenient fields read null, strict fields fail; names inside a list too")
    void nullMissingAndUnknownUnchanged() {
        JsonMapper mapper = JsonMapper.shared();
        assertThat(mapper.readValue("{\"message\":\"hi\",\"finishReason\":null}", ChatResponse.class).finishReason()).isNull();
        assertThat(mapper.readValue("{\"message\":\"hi\",\"finishReason\":\"NEWER\"}", ChatResponse.class).finishReason()).isNull();
        assertThat(mapper.readValue("{\"modelName\":\"m\",\"executionLocation\":\"EDGE\"}", ModelInfo.class).executionLocation()).isNull();
        assertThat(mapper.readValue("{\"modelName\":\"m\"}", ModelInfo.class).executionLocation()).isNull();
        assertThat(mapper.readValue("{\"status\":\"DEGRADED\"}", NodeHealthResponse.class).status()).isNull();
        assertThat(mapper.readValue("{\"messages\":[]}", RoutingRequest.class).dataRoutingPolicy()).isNotNull();
        assertThatThrownBy(() -> mapper.readValue("{\"messages\":[],\"dataRoutingPolicy\":\"LOCAL_FIRST\"}", RoutingRequest.class))
                .isInstanceOf(MismatchedInputException.class);
        assertThatThrownBy(() -> mapper.readValue("{\"messages\":[{\"role\":\"DEVELOPER\",\"content\":\"x\"}]}", WorkerRequest.class))
                .isInstanceOf(MismatchedInputException.class);

        // directly as a value / inside containers
        assertThat(mapper.readValue("\"ASSISTANT\"", ChatRole.class)).isEqualTo(ChatRole.ASSISTANT);
        assertThat(mapper.readValue("[\"USER\",\"TOOL\"]", ChatRole[].class)).containsExactly(ChatRole.USER, ChatRole.TOOL);
        assertThatThrownBy(() -> mapper.readValue("[\"USER\",1]", ChatRole[].class)).isInstanceOf(MismatchedInputException.class);
        assertThatThrownBy(() -> mapper.readValue("{\"a\":2}",
                mapper.getTypeFactory().constructMapType(Map.class, String.class, ChatRole.class))).isInstanceOf(MismatchedInputException.class);
        assertThatThrownBy(() -> mapper.readValue("1", ChatRole.class)).isInstanceOf(MismatchedInputException.class);
    }

    @Test
    @DisplayName("writing is unchanged: enums are written as their names")
    void serializationUnchanged() {
        assertThat(JsonMapper.shared().writeValueAsString(new ChatStreamResponse("a", List.of(), FinishReason.STOP, null)))
                .contains("\"finishReason\":\"STOP\"");
    }
}
