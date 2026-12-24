package com.inframesh.node.worker;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.filter.NodeApiKeyPolicy;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.http.server.RequestPath;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Tracks DIRECT inference calls of a Servlet (Spring MVC) Worker in {@link DirectCallRegistry}. It runs after
 * {@link com.inframesh.node.filter.NodeApiKeyServletFilter}: only authenticated calls are tracked.
 * <p>
 * A synchronous handler has ended when it returns - it keeps running after the caller has disconnected. An asynchronous one
 * (a reactive type, {@code DeferredResult}, {@code SseEmitter}) has ended when it completed its response; when the response failed or
 * timed out instead, e.g. because the caller is gone, nothing here shows whether the work behind it stopped. The end is then known only
 * for a handler that described that work with {@link WorkerCalls} on the request thread, e.g. while building the Flux it returns.
 * A call whose id runs or has run here is answered {@code 409} without reaching the handler.
 */
public class DirectCallServletFilter extends OncePerRequestFilter implements Ordered {

    private final DirectCallRegistry registry;

    public DirectCallServletFilter(DirectCallRegistry registry) {
        this.registry = registry;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        DirectCallHeaders headers = DirectCallHeaders.of(request.getMethod(),
                RequestPath.parse(request.getRequestURI(), request.getContextPath()).pathWithinApplication().value(),
                request.getHeader(NodeEndpoints.WORKER_CALL_ID_HEADER), request.getHeader(NodeEndpoints.WORKER_CALL_TOKEN_HEADER));
        if (headers == null) {
            filterChain.doFilter(request, response);
            return;
        }
        DirectCallRegistry.Call call = registry.start(headers.callId(), headers.token());
        if (call == null) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            return;
        }
        boolean async = false;
        try {
            call.work.bind();
            try {
                filterChain.doFilter(request, response);
            } finally {
                TrackedCall.unbind();
            }
            if (request.isAsyncStarted()) {
                request.getAsyncContext().addListener(new AsyncEnd(call));
                async = true;
            }
        } finally {
            if (!async) {
                call.finished();
            }
        }
    }

    @Override
    public int getOrder() {
        return NodeApiKeyPolicy.FILTER_ORDER + 1;
    }

    private static final class AsyncEnd implements AsyncListener {

        private final DirectCallRegistry.Call call;

        private AsyncEnd(DirectCallRegistry.Call call) {
            this.call = call;
        }

        @Override
        public void onComplete(AsyncEvent event) {
            call.finished();
        }

        @Override
        public void onTimeout(AsyncEvent event) {
            call.cancelled();
        }

        @Override
        public void onError(AsyncEvent event) {
            call.cancelled();
        }

        @Override
        public void onStartAsync(AsyncEvent event) {
            event.getAsyncContext().addListener(this); // a new async cycle drops the listeners of the previous one
        }
    }
}
