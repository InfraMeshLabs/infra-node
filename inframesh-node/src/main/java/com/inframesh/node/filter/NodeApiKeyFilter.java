package com.inframesh.node.filter;

import com.inframesh.node.properties.NodeProperties;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * WebFlux side of {@link NodeApiKeyPolicy} - the same decision as {@link NodeApiKeyServletFilter}.
 */
public class NodeApiKeyFilter implements WebFilter, Ordered {

    private final NodeApiKeyPolicy policy;

    public NodeApiKeyFilter(NodeProperties properties) {
        this.policy = new NodeApiKeyPolicy(properties);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        NodeApiKeyPolicy.Decision decision = policy.decide(request.getPath().value(), request.getPath().pathWithinApplication(),
                request.getHeaders().getFirst(NodeApiKeyPolicy.API_KEY_HEADER));

        return switch (decision) {
            case ALLOW -> chain.filter(exchange);
            case BAD_REQUEST -> reject(exchange, HttpStatus.BAD_REQUEST);
            case UNAUTHORIZED -> reject(exchange, HttpStatus.UNAUTHORIZED);
        };
    }

    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }

    @Override
    public int getOrder() {
        return NodeApiKeyPolicy.FILTER_ORDER;
    }
}
