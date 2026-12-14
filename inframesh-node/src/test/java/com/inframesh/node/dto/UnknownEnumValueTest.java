package com.inframesh.node.dto;

import com.inframesh.node.dto.registration.NodeRegistrationRequest;
import com.inframesh.node.dto.router.ModelInfo;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.ExecutionLocation;
import com.inframesh.node.enums.FinishReason;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.NodeStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1 (0.1.15): unknown enum values are read per field - reply / status fields become null (the safe "unknown"), request-meaning and
 * security fields keep failing. The SDK's own OUTBOUND mapper (JsonMapper.shared()) has no global leniency; a Spring app's default
 * mapper reads the same annotations.
 */
@DisplayName("Unknown enum values - lenient reply / status fields, strict request / security fields")
class UnknownEnumValueTest {

    private final JsonMapper mapper = JsonMapper.shared();

    @Test
    @DisplayName("finishReason: known values unchanged; unknown / null / missing read as null, the content is kept")
    void finishReason() {
        assertThat(mapper.readValue("{\"message\":\"hi\",\"finishReason\":\"STOP\"}", ChatResponse.class).finishReason()).isEqualTo(FinishReason.STOP);
        ChatResponse unknown = mapper.readValue("{\"message\":\"hi\",\"finishReason\":\"PAUSED_BY_A_NEWER_WORKER\",\"usage\":{\"totalTokens\":3}}", ChatResponse.class);
        assertThat(unknown.finishReason()).isNull();
        assertThat(unknown.message()).isEqualTo("hi");
        assertThat(unknown.usage().totalTokens()).isEqualTo(3L);
        assertThat(mapper.readValue("{\"message\":\"hi\",\"finishReason\":null}", ChatResponse.class).finishReason()).isNull();
        assertThat(mapper.readValue("{\"message\":\"hi\"}", ChatResponse.class).finishReason()).isNull();

        ChatStreamResponse chunk = mapper.readValue("{\"content\":\"a\",\"finishReason\":\"SOMETHING_NEW\"}", ChatStreamResponse.class);
        assertThat(chunk.finishReason()).isNull();
        assertThat(chunk.content()).isEqualTo("a");
        assertThat(mapper.readValue("{\"content\":\"a\",\"finishReason\":\"ERROR\"}", ChatStreamResponse.class).finishReason()).isEqualTo(FinishReason.ERROR);
    }

    @Test
    @DisplayName("health status: unknown reads as null - never UP; the rest of the health (capabilities, revision) is kept")
    void healthStatus() {
        NodeHealthResponse unknown = mapper.readValue(
                "{\"status\":\"DEGRADED\",\"capabilities\":[\"TOOL_CALLING\"],\"capabilityRevision\":2}", NodeHealthResponse.class);
        assertThat(unknown.status()).isNotEqualTo(NodeStatus.UP);
        assertThat(unknown.status()).isNull();
        assertThat(unknown.capabilities()).containsExactly("TOOL_CALLING");
        assertThat(unknown.declaresToolCapabilities()).isTrue();
        assertThat(mapper.readValue("{\"status\":\"UP\"}", NodeHealthResponse.class).status()).isEqualTo(NodeStatus.UP);
        assertThat(mapper.readValue("{\"status\":\"DOWN\"}", NodeHealthResponse.class).status()).isEqualTo(NodeStatus.DOWN);
        assertThat(mapper.readValue("{}", NodeHealthResponse.class).status()).isNull();
    }

    @Test
    @DisplayName("executionLocation: unknown reads as null, which is 'not LOCAL' - the request is still readable")
    void executionLocation() {
        ModelInfo unknown = mapper.readValue("{\"provider\":\"p\",\"modelName\":\"m\",\"executionLocation\":\"EDGE\"}", ModelInfo.class);
        assertThat(unknown.executionLocation()).isNotEqualTo(ExecutionLocation.LOCAL);
        assertThat(unknown.executionLocation()).isNull();
        assertThat(mapper.readValue("{\"executionLocation\":\"LOCAL\"}", ModelInfo.class).executionLocation()).isEqualTo(ExecutionLocation.LOCAL);
        assertThat(mapper.readValue("{\"executionLocation\":\"EXTERNAL\"}", ModelInfo.class).executionLocation()).isEqualTo(ExecutionLocation.EXTERNAL);

        RoutingRequest request = mapper.readValue("{\"messages\":[],\"workers\":[{\"workerId\":7,\"models\":[{\"modelName\":\"m\",\"executionLocation\":\"EDGE\"}]}]}",
                RoutingRequest.class);
        assertThat(request.workers()).singleElement().satisfies(worker -> assertThat(worker.models()).singleElement()
                .satisfies(model -> assertThat(model.executionLocation()).isNull()));
    }

    @Test
    @DisplayName("request meaning and security stay strict: role, toolChoice.mode, responseFormat.type, dataRoutingPolicy, nodeType reject unknown values")
    void requestAndSecurityEnumsStayStrict() {
        List<String> workerRequests = List.of(
                "{\"messages\":[{\"role\":\"DEVELOPER\",\"content\":\"x\"}]}",
                "{\"messages\":[],\"toolChoice\":{\"mode\":\"ANY\"}}",
                "{\"messages\":[],\"responseFormat\":{\"type\":\"XML\"}}");
        for (String json : workerRequests) {
            assertThatThrownBy(() -> mapper.readValue(json, WorkerRequest.class)).as(json).isInstanceOf(RuntimeException.class);
        }
        assertThatThrownBy(() -> mapper.readValue("{\"messages\":[],\"dataRoutingPolicy\":\"LOCAL_FIRST\"}", RoutingRequest.class))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> mapper.readValue("{\"registrationToken\":\"t\",\"name\":\"n\",\"nodeType\":\"GATEWAY\"}", NodeRegistrationRequest.class))
                .isInstanceOf(RuntimeException.class);
        // a missing policy is still AUTO (unchanged), not a lenient fallback for unknown values
        assertThat(mapper.readValue("{\"messages\":[]}", RoutingRequest.class).dataRoutingPolicy()).isNotNull();
    }

    @Test
    @DisplayName("capabilities: only-unknown / empty / missing read as no capability; revision 2 keeps its 'complete declaration' meaning (no legacy fallback)")
    void capabilities() {
        NodeHealthResponse onlyFuture = mapper.readValue("{\"status\":\"UP\",\"capabilities\":[\"FROM_A_NEWER_SDK\"],\"capabilityRevision\":2}", NodeHealthResponse.class);
        assertThat(NodeCapability.parse(onlyFuture.capabilities())).isEmpty();
        assertThat(onlyFuture.declaresToolCapabilities()).isTrue();

        assertThat(NodeCapability.parse(mapper.readValue("{\"status\":\"UP\",\"capabilities\":[]}", NodeHealthResponse.class).capabilities())).isEmpty();
        NodeHealthResponse missing = mapper.readValue("{\"status\":\"UP\"}", NodeHealthResponse.class);
        assertThat(missing.capabilities()).isNull();
        assertThat(NodeCapability.parse(missing.capabilities())).isEmpty();
        assertThat(missing.declaresToolCapabilities()).isFalse();
    }
}
