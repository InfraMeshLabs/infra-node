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
 * instead (the caller is gone):
 * <ul>
 *     <li>stream: cancelling the handler's stream ends it - the same rule as over OUTBOUND (wire-protocol.md §4.5.1);</li>
 *     <li>invoke: cancelling does not stop blocking work, so the end is known only for a handler that runs it through
 *     {@link DirectCalls#blocking}; otherwise the call is forgotten.</li>
 * </ul>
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
                            call.cancelled(headers.stream());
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
