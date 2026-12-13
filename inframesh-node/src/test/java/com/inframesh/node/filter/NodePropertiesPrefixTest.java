package com.inframesh.node.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.inframesh.node.autoconfigure.NodeAutoConfiguration;
import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;
import com.inframesh.node.router.DirectRouteRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;
import java.util.UUID;

import static com.inframesh.node.filter.NodeApiKeyHttpTest.KEY;
import static com.inframesh.node.filter.NodeApiKeyHttpTest.port;
import static com.inframesh.node.filter.NodeApiKeyHttpTest.start;
import static com.inframesh.node.filter.NodeApiKeyHttpTest.status;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * U5 (0.1.15): inframesh.node.{api-key, capabilities, public-paths} is the standard prefix, infra.node.* a per-key alias.
 * The standard key wins when it is set at all (also when empty); conflicts are logged by key name only.
 */
@DisplayName("Settings prefix - inframesh.node standard, infra.node alias, per-key precedence")
class NodePropertiesPrefixTest {

    private static final UUID STANDARD_KEY = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final UUID ALIAS_KEY = UUID.fromString("00000000-0000-4000-8000-00000000000b");

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger binderLogger = (Logger) LoggerFactory.getLogger("com.inframesh.node.autoconfigure.NodePropertiesBinder");

    @BeforeEach
    void captureLogs() {
        logs.start();
        binderLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        binderLogger.detachAppender(logs);
    }

    @Test
    @DisplayName("standard only / alias only / both equal / nothing set")
    void eachPrefixAlone() {
        runner.withPropertyValues("inframesh.node.api-key=" + STANDARD_KEY, "inframesh.node.capabilities=TOOL_CALLING", "inframesh.node.public-paths=/ping")
                .run(context -> assertThat(context.getBean(NodeProperties.class))
                        .isEqualTo(new NodeProperties(STANDARD_KEY, java.util.Set.of(NodeCapability.TOOL_CALLING), java.util.List.of("/ping"))));
        runner.withPropertyValues("infra.node.api-key=" + ALIAS_KEY, "infra.node.capabilities=TOOL_CALLING", "infra.node.public-paths=/ping")
                .run(context -> assertThat(context.getBean(NodeProperties.class))
                        .isEqualTo(new NodeProperties(ALIAS_KEY, java.util.Set.of(NodeCapability.TOOL_CALLING), java.util.List.of("/ping"))));
        assertThat(logs.list).anyMatch(e -> e.getFormattedMessage().contains("Using infra.node.* for [api-key, capabilities, public-paths]"));
        logs.list.clear();

        runner.withPropertyValues("inframesh.node.api-key=" + STANDARD_KEY, "infra.node.api-key=" + STANDARD_KEY)
                .run(context -> assertThat(context.getBean(NodeProperties.class).apiKey()).isEqualTo(STANDARD_KEY));
        assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().contains("different values"));

        runner.run(context -> assertThat(context.getBean(NodeProperties.class)).isEqualTo(new NodeProperties(null, java.util.Set.of(), java.util.List.of())));
    }

    @Test
    @DisplayName("different values: the standard key wins per key, the WARN names the keys and never the values; keys mix freely")
    void conflictAndMix() {
        runner.withPropertyValues("inframesh.node.api-key=" + STANDARD_KEY, "infra.node.api-key=" + ALIAS_KEY,
                        "infra.node.capabilities=STRUCTURED_OUTPUT_JSON_OBJECT")
                .run(context -> {
                    NodeProperties properties = context.getBean(NodeProperties.class);
                    assertThat(properties.apiKey()).isEqualTo(STANDARD_KEY);
                    assertThat(properties.capabilities()).containsExactly(NodeCapability.STRUCTURED_OUTPUT_JSON_OBJECT);
                });
        assertThat(logs.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                && e.getFormattedMessage().contains("inframesh.node.api-key and infra.node.api-key are both set to different values"));
        assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().contains(STANDARD_KEY.toString()) || e.getFormattedMessage().contains(ALIAS_KEY.toString()));
    }

    @Test
    @DisplayName("an empty standard value is set, not missing: it is not replaced by the alias (empty api-key = no key, empty list = none)")
    void emptyIsNotUnset() {
        runner.withPropertyValues("inframesh.node.api-key=", "infra.node.api-key=" + ALIAS_KEY,
                        "inframesh.node.capabilities=", "infra.node.capabilities=TOOL_CALLING", "inframesh.node.public-paths=", "infra.node.public-paths=/ping")
                .run(context -> assertThat(context.getBean(NodeProperties.class)).isEqualTo(new NodeProperties(null, java.util.Set.of(), java.util.List.of())));
    }

    @Test
    @DisplayName("environment variables (the real systemEnvironment source): INFRAMESH_NODE_* and the old INFRA_NODE_* both bind; the standard key wins over an alias key from a higher-priority source")
    void environmentVariables() {
        runner.withInitializer(context -> context.getEnvironment().getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("INFRAMESH_NODE_API_KEY", STANDARD_KEY.toString(), "INFRAMESH_NODE_CAPABILITIES_0", "TOOL_CALLING", "INFRA_NODE_PUBLIC_PATHS", "/ping"))))
                .run(context -> assertThat(context.getBean(NodeProperties.class))
                        .isEqualTo(new NodeProperties(STANDARD_KEY, java.util.Set.of(NodeCapability.TOOL_CALLING), java.util.List.of("/ping"))));
        runner.withInitializer(context -> context.getEnvironment().getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("INFRA_NODE_API_KEY", ALIAS_KEY.toString()))))
                .withPropertyValues("inframesh.node.api-key=" + STANDARD_KEY)
                .run(context -> assertThat(context.getBean(NodeProperties.class).apiKey()).isEqualTo(STANDARD_KEY));
    }

    @Test
    @DisplayName("DIRECT_ROUTE_CANCEL declared under the standard prefix turns the cancel endpoint on (same resolution as the bean)")
    void routeCancelConditionUsesTheStandardKey() {
        new WebApplicationContextRunner().withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class))
                .withPropertyValues("inframesh.node.capabilities=DIRECT_ROUTE_CANCEL")
                .run(context -> assertThat(context).hasSingleBean(DirectRouteRegistry.class));
        new WebApplicationContextRunner().withConfiguration(AutoConfigurations.of(NodeAutoConfiguration.class))
                .withPropertyValues("inframesh.node.capabilities=TOOL_CALLING", "infra.node.capabilities=DIRECT_ROUTE_CANCEL")
                .run(context -> assertThat(context).doesNotHaveBean(DirectRouteRegistry.class));
    }

    @Test
    @DisplayName("real HTTP: a standard key overrides the alias key, an empty standard key rejects every request (no fall back to the alias), public-paths keep /api protected")
    void authenticationContract() throws Exception {
        String other = UUID.randomUUID().toString();
        try (ConfigurableApplicationContext context = start(WebApplicationType.SERVLET, "inframesh.node.api-key=" + other)) {
            assertThat(status(port(context), "POST", NodeEndpoints.INVOKE, other)).isEqualTo(200);
            assertThat(status(port(context), "POST", NodeEndpoints.INVOKE, KEY)).isEqualTo(401);
        }
        try (ConfigurableApplicationContext context = start(WebApplicationType.SERVLET, "inframesh.node.api-key=", "inframesh.node.public-paths=/public/ping")) {
            assertThat(status(port(context), "POST", NodeEndpoints.INVOKE, KEY)).isEqualTo(401);
            assertThat(status(port(context), "GET", NodeEndpoints.HEALTH, KEY)).isEqualTo(401);
            assertThat(status(port(context), "GET", "/public/ping", null)).isEqualTo(200);
        }
    }
}
