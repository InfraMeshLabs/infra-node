package com.inframesh.node.router;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.filter.NodeApiKeyPolicy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.http.server.RequestPath;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Tracks a DIRECT route call ({@code POST} {@link NodeEndpoints#ROUTE} / {@link NodeEndpoints#ROUTE_V2} carrying
 * {@link NodeEndpoints#ROUTE_CALL_ID_HEADER}) in {@link DirectRouteRegistry} while the Router's own handler runs, so the Router
 * application needs no code for it. It runs after {@link com.inframesh.node.filter.NodeApiKeyServletFilter}: only authenticated
 * calls are tracked.
 * <p>
 * The handler must run on the request thread (a plain synchronous controller method) - that thread is the one a cancel interrupts.
 * A request without the header (an older Console) or with a malformed one is served untracked, exactly as before. A call
 * already running or cancelled before it started is answered {@code 409} without reaching the handler.
 */
public class DirectRouteCallFilter extends OncePerRequestFilter implements Ordered {

    private final DirectRouteRegistry registry;

    public DirectRouteCallFilter(DirectRouteRegistry registry) {
        this.registry = registry;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String callId = routeCallId(request);
        if (callId == null) {
            filterChain.doFilter(request, response);
            return;
        }
        if (!registry.start(callId)) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            return;
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            registry.end(callId);
        }
    }

    private static String routeCallId(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod())) {
            return null;
        }
        String path = RequestPath.parse(request.getRequestURI(), request.getContextPath()).pathWithinApplication().value();
        if (!path.equals(NodeEndpoints.ROUTE) && !path.equals(NodeEndpoints.ROUTE_V2)) {
            return null;
        }
        return NodeEndpoints.parseRouteCallId(request.getHeader(NodeEndpoints.ROUTE_CALL_ID_HEADER));
    }

    @Override
    public int getOrder() {
        return NodeApiKeyPolicy.FILTER_ORDER + 1;
    }
}
