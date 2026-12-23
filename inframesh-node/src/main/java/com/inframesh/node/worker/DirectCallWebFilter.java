package com.inframesh.node.worker;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.filter.NodeApiKeyPolicy;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * WebFlux side of {@link DirectCallServletFilter}. A call has ended when its response completed or failed. When it was cancelled
 * instead (the caller is gone), nothing here shows whether the work behind it stopped - blocking work, work on a thread of its own and
 * a shared (hot) publisher go on. The end is then known only for a handler that says so with {@link DirectCalls}; otherwise the call is
 * forgotten.
 */
public class DirectCallWebFilter implements WebFilter, Ordered {

    private final DirectCallRegistry registry;

    public DirectCallWebFilter(DirectCallRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        DirectCallHeaders headers = DirectCallHeaders.of(request.getMethod().name(), request.getPath().pathWithinApplication().value(),
                request.getHeaders().getFirst(NodeEndpoints.WORKER_CALL_ID_HEADER), request.getHeaders().getFirst(NodeEndpoints.WORKER_CALL_TOKEN_HEADER));
        if (headers == null) {
            return chain.filter(exchange);
        }
        return Mono.defer(() -> {
            DirectCallRegistry.Call call = registry.start(headers.callId(), headers.token());
            if (call == null) {
                exchange.getResponse().setStatusCode(HttpStatus.CONFLICT);
                return exchange.getResponse().setComplete();
            }
            return chain.filter(exchange)
                    .contextWrite(context -> context.put(DirectCalls.CONTEXT_KEY, call))
                    .doFinally(signal -> {
                        if (signal == SignalType.CANCEL) {
                            call.cancelled();
                        } else {
                            call.finished();
                        }
                    });
        });
    }

    @Override
    public int getOrder() {
        return NodeApiKeyPolicy.FILTER_ORDER + 1;
    }
}
