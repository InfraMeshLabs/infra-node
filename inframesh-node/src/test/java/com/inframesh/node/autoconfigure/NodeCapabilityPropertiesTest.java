package com.inframesh.node.autoconfigure;

import com.inframesh.node.controller.HealthCheckController;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** infra.node.capabilities: none by default, reported by DIRECT GET /api/v1/health, unknown names fail startup. */
class NodeCapabilityPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class));

    @Test
    void noCapabilitiesByDefault() {
        contextRunner.run(context -> {
            assertThat(context.getBean(NodeProperties.class).capabilities()).isEmpty();
            assertThat(context.getBean(HealthCheckController.class).health().capabilities()).isEmpty();
        });
    }

    @Test
    void declaredCapabilitiesAreReportedInDirectHealth() {
        contextRunner
                .withPropertyValues("infra.node.api-key=" + UUID.randomUUID(),
                        "infra.node.capabilities=STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT,STRUCTURED_OUTPUT_JSON_OBJECT")
                .run(context -> {
                    assertThat(context.getBean(NodeProperties.class).capabilities())
                            .containsExactlyInAnyOrder(NodeCapability.STRUCTURED_OUTPUT_JSON_OBJECT, NodeCapability.STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT);
                    assertThat(context.getBean(NodeProperties.class).apiKey()).isNotNull();
                    assertThat(context.getBean(HealthCheckController.class).health().capabilities())
                            .containsExactly("STRUCTURED_OUTPUT_JSON_OBJECT", "STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT");
                });
    }

    @Test
    void unknownCapabilityFailsStartup() {
        contextRunner.withPropertyValues("infra.node.capabilities=STRUCTURED_OUTPUT_XML")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void oldConstructorKeepsWorking() {
        UUID key = UUID.randomUUID();
        assertThat(new NodeProperties(key).capabilities()).isEmpty();
        assertThat(new NodeProperties(key).apiKey()).isEqualTo(key);
    }

    @Test
    void routerDeclaresSchemaSensitivityTheSameWay() {
        contextRunner.withPropertyValues("infra.node.capabilities=ROUTING_RESPONSE_SCHEMA_SENSITIVITY")
                .run(context -> assertThat(context.getBean(HealthCheckController.class).health().capabilities())
                        .containsExactly("ROUTING_RESPONSE_SCHEMA_SENSITIVITY"));
    }
}
