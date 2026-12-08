package com.inframesh.node.dto;

import com.inframesh.node.autoconfigure.NodeAutoConfiguration;
import com.inframesh.node.controller.HealthCheckController;
import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.NodeStatus;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * capabilityRevision (0.1.10): reported by the SDK's own health, absent from older nodes and from health built without it, and only
 * the exact revision makes a missing tool capability an explicit "not supported".
 */
class CapabilityRevisionTest {

    private final JsonMapper mapper = JsonMapper.shared();

    @Test
    void sdkHealthReportsRevisionWithTheDeclaredCapabilities() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class))
                .withPropertyValues("infra.node.capabilities=TOOL_CALLING,TOOL_CHOICE_NAMED,DIRECT_PROTOCOL_V3")
                .run(context -> {
                    NodeHealthResponse health = context.getBean(HealthCheckController.class).health();
                    assertThat(health.capabilityRevision()).isEqualTo(NodeHealthResponse.CAPABILITY_REVISION).isEqualTo(2);
                    assertThat(health.declaresToolCapabilities()).isTrue();
                    assertThat(health.capabilities()).containsExactly("TOOL_CALLING", "TOOL_CHOICE_NAMED", "DIRECT_PROTOCOL_V3");
                });
        // Declaring nothing is still revision 2: every tool capability is explicitly unsupported.
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class))
                .run(context -> assertThat(context.getBean(HealthCheckController.class).health().declaresToolCapabilities()).isTrue());
    }

    @Test
    void existingConstructorsReportNoRevision() {
        NodeHealthResponse three = new NodeHealthResponse(NodeStatus.UP, null, null);
        NodeHealthResponse four = new NodeHealthResponse(NodeStatus.UP, null, null, List.of("STRUCTURED_OUTPUT_JSON_OBJECT"));
        assertThat(three.capabilities()).isEmpty();
        assertThat(three.capabilityRevision()).isNull();
        assertThat(four.capabilityRevision()).isNull();
        assertThat(four.declaresToolCapabilities()).isFalse();
    }

    @Test
    void olderHealthPayloadsReadAsRevisionUnknown() {
        // 0.1.7 (no capabilities), 0.1.8 / 0.1.9 (capabilities, no revision).
        for (String json : List.of("{\"status\":\"UP\",\"system\":null,\"runtime\":{\"activeRequests\":0}}",
                "{\"status\":\"UP\",\"runtime\":{\"activeRequests\":1},\"capabilities\":[\"STRUCTURED_OUTPUT_JSON_OBJECT\"]}",
                "{\"status\":\"UP\",\"capabilities\":[\"STRUCTURED_OUTPUT_WITH_TOOLS\",\"DIRECT_PROTOCOL_V2\"]}")) {
            NodeHealthResponse health = mapper.readValue(json, NodeHealthResponse.class);
            assertThat(health.status()).isEqualTo(NodeStatus.UP);
            assertThat(health.capabilityRevision()).isNull();
            assertThat(health.declaresToolCapabilities()).isFalse();
        }
    }

    @Test
    void unknownRevisionIsNotRevisionTwoAndUnknownCapabilitiesAreDropped() {
        NodeHealthResponse future = mapper.readValue(
                "{\"status\":\"UP\",\"capabilities\":[\"TOOL_CALLING\",\"TOOL_CALLING_V9\"],\"capabilityRevision\":3,\"newField\":true}",
                NodeHealthResponse.class);
        assertThat(future.capabilityRevision()).isEqualTo(3);
        assertThat(future.declaresToolCapabilities()).isFalse();
        assertThat(NodeCapability.parse(future.capabilities())).containsExactly(NodeCapability.TOOL_CALLING);

        assertThat(mapper.readValue("{\"status\":\"UP\",\"capabilityRevision\":1}", NodeHealthResponse.class).declaresToolCapabilities()).isFalse();
    }

    @Test
    void revisionRoundTripsAndTheHelperIsNotSerialized() {
        String json = mapper.writeValueAsString(new NodeHealthResponse(NodeStatus.UP, null, null, List.of("TOOL_CALLING"), 2));
        assertThat(json).contains("\"capabilityRevision\":2").doesNotContain("declaresToolCapabilities");
        assertThat(mapper.readValue(json, NodeHealthResponse.class).declaresToolCapabilities()).isTrue();
        assertThat(mapper.writeValueAsString(new NodeHealthResponse(NodeStatus.UP, null, null))).doesNotContain("declaresToolCapabilities");
    }

    @Test
    void endpointsKeepV1V2AndAddWorkerV3() {
        assertThat(NodeEndpoints.HEALTH).isEqualTo("/api/v1/health");
        assertThat(List.of(NodeEndpoints.INVOKE, NodeEndpoints.STREAM, NodeEndpoints.ROUTE))
                .containsExactly("/api/v1/invoke", "/api/v1/stream", "/api/v1/route");
        assertThat(List.of(NodeEndpoints.INVOKE_V2, NodeEndpoints.STREAM_V2, NodeEndpoints.ROUTE_V2))
                .containsExactly("/api/v2/invoke", "/api/v2/stream", "/api/v2/route");
        assertThat(List.of(NodeEndpoints.INVOKE_V3, NodeEndpoints.STREAM_V3)).containsExactly("/api/v3/invoke", "/api/v3/stream");
    }
}
