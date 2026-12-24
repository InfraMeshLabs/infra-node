package com.inframesh.node.worker;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.filter.NodeApiKeyPolicy;
import org.reactivestreams.Publisher;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * WebFlux side of {@link DirectCallServletFilter}. A call has ended when its response completed or failed. When it was cancelled
 * or its body cut off instead (the caller is gone), nothing here shows whether the work behind it stopped - blocking work, work on a thread of its own and
 * a shared (hot) publisher go on. The end is then known only for a handler that says so with {@link WorkerCalls}; otherwise the call is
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
            TrackedResponse response = new TrackedResponse(exchange.getResponse());
            return chain.filter(exchange.mutate().response(response).build())
                    .contextWrite(context -> context.put(WorkerCalls.CONTEXT_KEY, call.work))
                    .doFinally(signal -> {
                        if (signal == SignalType.CANCEL || response.bodyCutOff) {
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

    /**
     * Whether the body reached its own end. When the caller goes away while a body is being written, the server cancels the body but
     * completes the exchange - by its signal alone that looks like a call that ended.
     */
    private static final class TrackedResponse extends ServerHttpResponseDecorator {

        private volatile boolean bodyCutOff;

        private TrackedResponse(ServerHttpResponse delegate) {
            super(delegate);
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            return super.writeWith(track(body));
        }

        @Override
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
            return super.writeAndFlushWith(track(body));
        }

        // A Mono stays a Mono: the response treats it differently (Content-Length, an error before the commit).
        private <T> Publisher<T> track(Publisher<T> body) {
            return body instanceof Mono<T> mono
                    ? mono.doOnSubscribe(s -> bodyCutOff = true).doOnTerminate(() -> bodyCutOff = false)
                    : Flux.from(body).doOnSubscribe(s -> bodyCutOff = true).doOnTerminate(() -> bodyCutOff = false);
        }
    }
}
