package com.inframesh.node.autoconfigure;

import com.inframesh.node.connection.ResponseFormatGuard;
import com.inframesh.node.connection.ToolCallingGuard;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;

import java.util.Set;

import com.inframesh.node.connection.NodeConnectionProperties;
import com.inframesh.node.connection.NodeMessageHandler;
import com.inframesh.node.connection.NodeRequestHandler;
import com.inframesh.node.connection.NodeStreamRequestHandler;
import com.inframesh.node.connection.OutboundNodeConnection;
import com.inframesh.node.connection.WebSocketOutboundNodeConnection;
import com.inframesh.node.monitor.ActiveRequestCounter;
import com.inframesh.node.service.NodeHealthService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;

import javax.net.ssl.SSLContext;
import java.net.URI;

/**
 * Wires the persistent Console connection for any node (Worker or Router),
 * only when it is configured for {@code inframesh.node.connection-mode: OUTBOUND}.
 *
 * When the property is absent or set to {@code DIRECT}, no bean is created
 * and no outbound WebSocket client is started - existing DIRECT nodes are
 * completely unaffected by having infra-node on the classpath.
 */
@AutoConfiguration(after = NodeAutoConfiguration.class)
@EnableConfigurationProperties(NodeConnectionProperties.class)
@ConditionalOnProperty(prefix = "inframesh.node", name = "connection-mode", havingValue = "OUTBOUND")
public class OutboundNodeConnectionAutoConfiguration {

    /**
     * The {@link NodeRequestHandler} bean is optional: a node that opts into OUTBOUND but
     * defines none still connects and heartbeats normally - it just rejects REQUESTs with an
     * ERROR instead of serving them. At most one may be defined. The same goes for the
     * {@link NodeStreamRequestHandler} bean: without one, STREAM_REQUEST and CANCEL are left to
     * the {@link NodeMessageHandler}s.
     * <p>
     * HEALTH is reported from the same {@link NodeHealthService} behind DIRECT's
     * {@code GET /api/v1/health}, so Worker and Router push exactly the payload Console would
     * otherwise pull. Without that bean the node connects and heartbeats but reports no HEALTH.
     * <p>
     * The {@link ActiveRequestCounter} is the one {@link NodeHealthService} reads, so the Worker
     * inference served over this connection shows up as {@code runtime.activeRequests}.
     * <p>
     * {@code inframesh.node.outbound.ssl-bundle}, when set, names the Spring Boot SSL bundle whose {@link SSLContext} this
     * connection uses (see {@link NodeConnectionProperties.Outbound#getSslBundle()}).
     */
    @Bean
    @ConditionalOnMissingBean
    public OutboundNodeConnection outboundNodeConnection(NodeConnectionProperties properties,
                                                         ObjectProvider<NodeRequestHandler<?, ?>> requestHandler,
                                                         ObjectProvider<NodeStreamRequestHandler<?, ?>> streamRequestHandler,
                                                         ObjectProvider<NodeMessageHandler> messageHandlers,
                                                         ObjectProvider<NodeHealthService> healthService,
                                                         ObjectProvider<ActiveRequestCounter> activeRequestCounter,
                                                         ObjectProvider<NodeProperties> nodeProperties,
                                                         ObjectProvider<SslBundles> sslBundles) {
        NodeHealthService health = healthService.getIfAvailable();
        // A Worker handler only sees a responseFormat it declares (infra.node.capabilities, with tools only under
        // STRUCTURED_OUTPUT_WITH_TOOLS) and a Router handler a response schema only under ROUTING_RESPONSE_SCHEMA_SENSITIVITY -
        // others fail with UNSUPPORTED_RESPONSE_FORMAT before the handler runs. Then a Worker handler only sees tools / tool history /
        // a forced toolChoice it declares (TOOL_CALLING, TOOL_CHOICE_*), else UNSUPPORTED_TOOL_CALLING / UNSUPPORTED_TOOL_CHOICE.
        // The format check runs first (outer wrap). Without NodeProperties nothing is declared.
        NodeProperties node = nodeProperties.getIfAvailable();
        Set<NodeCapability> capabilities = node != null ? node.capabilities() : Set.of();
        return new WebSocketOutboundNodeConnection(
                properties, ResponseFormatGuard.wrap(ToolCallingGuard.wrap(requestHandler.getIfAvailable(), capabilities), capabilities),
                ResponseFormatGuard.wrap(ToolCallingGuard.wrap(streamRequestHandler.getIfAvailable(), capabilities), capabilities),
                messageHandlers.orderedStream().toList(), health != null ? health::getHealth : null,
                activeRequestCounter.getIfAvailable(), outboundSslContext(properties, sslBundles));
    }

    /**
     * The configured bundle's SSLContext, or {@code null} (JVM default TLS) when none is configured. Every way the setting
     * could be dropped fails startup instead - a node silently falling back to the default trust store would just fail its
     * handshakes (or, worse, present no client certificate) with nothing pointing at the setting.
     */
    static SSLContext outboundSslContext(NodeConnectionProperties properties, ObjectProvider<SslBundles> sslBundles) {
        String name = properties.getOutbound().getSslBundle();
        if (name == null || name.isBlank()) {
            return null;
        }
        String scheme = properties.getConsoleUrl() == null ? null : URI.create(properties.getConsoleUrl()).getScheme();
        if (!"https".equals(scheme) && !"wss".equals(scheme)) {
            throw new IllegalStateException("inframesh.node.outbound.ssl-bundle is set but inframesh.node.console-url is not https / wss - "
                    + "the bundle would never be used");
        }
        SslBundles bundles = sslBundles.getIfAvailable();
        if (bundles == null) {
            throw new IllegalStateException("inframesh.node.outbound.ssl-bundle=" + name + " is set but no SslBundles bean is available "
                    + "(Spring Boot SslAutoConfiguration)");
        }
        SslBundle bundle = bundles.getBundle(name.trim()); // NoSuchSslBundleException names the missing bundle
        if (bundle.getOptions().isSpecified()) {
            throw new IllegalStateException("SSL bundle '" + name + "' sets options (ciphers / enabled-protocols), which "
                    + "inframesh.node.outbound.ssl-bundle does not apply - remove them from the bundle");
        }
        return bundle.createSslContext();
    }
}
