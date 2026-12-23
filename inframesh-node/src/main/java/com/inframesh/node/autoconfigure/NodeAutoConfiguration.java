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
import com.inframesh.node.worker.DirectCallRegistry;
import com.inframesh.node.worker.DirectCallServletFilter;
import com.inframesh.node.worker.DirectCallStatusController;
import com.inframesh.node.worker.DirectCallWebFilter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

@AutoConfiguration
public class NodeAutoConfiguration {

    // inframesh.node.* (standard) with infra.node.* as a per-key alias - see NodePropertiesBinder.
    @Bean
    public NodeProperties nodeProperties(Environment environment) {
        return NodePropertiesBinder.bind(environment, true);
    }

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
        // Declared capabilities (inframesh.node.capabilities / infra.node.capabilities) go out in every health payload - DIRECT GET /api/v1/health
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
            throw new IllegalStateException("DIRECT_ROUTE_CANCEL needs a Servlet (Spring MVC) Router (inframesh.node.capabilities / infra.node.capabilities)");
        }
    }

    static class DirectRouteCancelDeclared implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return declared(context, NodeCapability.DIRECT_ROUTE_CANCEL);
        }
    }

    // Status of DIRECT inference calls (DIRECT_WORKER_CALL_STATUS) - only in a node that declares it.
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication
    @Conditional(DirectCallStatusDeclared.class)
    static class DirectCallStatusConfiguration {

        @Bean
        public DirectCallRegistry directCallRegistry() {
            return new DirectCallRegistry();
        }

        @Bean
        public DirectCallStatusController directCallStatusController(DirectCallRegistry directCallRegistry) {
            return new DirectCallStatusController(directCallRegistry);
        }

        @Configuration(proxyBeanMethods = false)
        @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
        static class ServletTracking {

            @Bean
            public DirectCallServletFilter directCallServletFilter(DirectCallRegistry directCallRegistry) {
                return new DirectCallServletFilter(directCallRegistry);
            }
        }

        @Configuration(proxyBeanMethods = false)
        @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
        static class ReactiveTracking {

            @Bean
            public DirectCallWebFilter directCallWebFilter(DirectCallRegistry directCallRegistry) {
                return new DirectCallWebFilter(directCallRegistry);
            }
        }
    }

    static class DirectCallStatusDeclared implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return declared(context, NodeCapability.DIRECT_WORKER_CALL_STATUS);
        }
    }

    private static boolean declared(ConditionContext context, NodeCapability capability) {
        return NodePropertiesBinder.bind(context.getEnvironment(), false).capabilities().contains(capability);
    }
}
