package com.inframesh.node.autoconfigure;

import com.inframesh.node.collector.AppleGpuHealthCollector;
import com.inframesh.node.collector.GpuHealthCollector;
import com.inframesh.node.collector.NoopGpuHealthCollector;
import com.inframesh.node.collector.NvidiaGpuHealthCollector;
import com.inframesh.node.collector.SystemHealthCollector;
import com.inframesh.node.controller.HealthCheckController;
import com.inframesh.node.filter.NodeApiKeyFilter;
import com.inframesh.node.filter.NodeApiKeyServletFilter;
import com.inframesh.node.monitor.ActiveRequestCounter;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;
import com.inframesh.node.router.DirectRouteCallFilter;
import com.inframesh.node.router.DirectRouteCancelController;
import com.inframesh.node.router.DirectRouteRegistry;
import com.inframesh.node.service.NodeHealthService;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;

@AutoConfiguration
@EnableConfigurationProperties(NodeProperties.class)
public class NodeAutoConfiguration {

    @Bean
    public SystemHealthCollector systemHealthCollector() {
        return new SystemHealthCollector();
    }

    @Bean
    public GpuHealthCollector gpuHealthCollector(SystemHealthCollector systemHealthCollector) {
        if (NvidiaGpuHealthCollector.isAvailable()) {
            return new NvidiaGpuHealthCollector();
        }

        if (AppleGpuHealthCollector.isAvailable()) {
            return new AppleGpuHealthCollector(systemHealthCollector);
        }

        return new NoopGpuHealthCollector();
    }

    @Bean
    public ActiveRequestCounter activeRequestCounter() {
        return new ActiveRequestCounter();
    }

    @Bean
    public NodeHealthService nodeHealthService(SystemHealthCollector systemHealthCollector, GpuHealthCollector gpuHealthCollector, ActiveRequestCounter activeRequestCounter,
                                               NodeProperties properties) {
        // Declared capabilities (infra.node.capabilities) go out in every health payload - DIRECT GET /api/v1/health
        // and OUTBOUND HEALTH alike.
        return new NodeHealthService(systemHealthCollector, gpuHealthCollector, activeRequestCounter, properties.capabilities());
    }

    @Bean
    public HealthCheckController healthCheckController(NodeHealthService nodeHealthService) {
        return new HealthCheckController(nodeHealthService);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class ServletSecurityConfiguration {

        @Bean
        public NodeApiKeyServletFilter nodeApiKeyServletFilter(NodeProperties properties) {
            return new NodeApiKeyServletFilter(properties);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    static class ReactiveSecurityConfiguration {

        @Bean
        public NodeApiKeyFilter nodeApiKeyFilter(NodeProperties properties) {
            return new NodeApiKeyFilter(properties);
        }
    }

    // DIRECT route cancel (DIRECT_ROUTE_CANCEL) - only in a node that declares it, so a Worker or an undeclared Router serves no
    // cancel endpoint and tracks nothing.
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @Conditional(DirectRouteCancelDeclared.class)
    static class DirectRouteCancelConfiguration {

        @Bean
        public DirectRouteRegistry directRouteRegistry() {
            return new DirectRouteRegistry();
        }

        @Bean
        public DirectRouteCallFilter directRouteCallFilter(DirectRouteRegistry directRouteRegistry) {
            return new DirectRouteCallFilter(directRouteRegistry);
        }

        @Bean
        public DirectRouteCancelController directRouteCancelController(DirectRouteRegistry directRouteRegistry) {
            return new DirectRouteCancelController(directRouteRegistry);
        }
    }

    // The cancel interrupts the request thread, which a reactive handler does not run on - refuse the declaration instead of
    // reporting a contract the node does not keep.
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @Conditional(DirectRouteCancelDeclared.class)
    static class ReactiveDirectRouteCancelConfiguration {

        ReactiveDirectRouteCancelConfiguration() {
            throw new IllegalStateException("infra.node.capabilities DIRECT_ROUTE_CANCEL needs a Servlet (Spring MVC) Router");
        }
    }

    static class DirectRouteCancelDeclared implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return Binder.get(context.getEnvironment()).bind("infra.node.capabilities", Bindable.setOf(NodeCapability.class))
                    .map(capabilities -> capabilities.contains(NodeCapability.DIRECT_ROUTE_CANCEL)).orElse(false);
        }
    }
}
