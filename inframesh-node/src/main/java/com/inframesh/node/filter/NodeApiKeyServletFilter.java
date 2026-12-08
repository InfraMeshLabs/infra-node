package com.inframesh.node.filter;

import com.inframesh.node.properties.NodeProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.http.server.RequestPath;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Servlet side of {@link NodeApiKeyPolicy}. Spring Boot registers a {@link OncePerRequestFilter} for every dispatcher type: it
 * decides on the REQUEST dispatch and on every internal FORWARD / INCLUDE (on the target path), and leaves the ASYNC / ERROR
 * dispatches of an already admitted request alone.
 */
public class NodeApiKeyServletFilter extends OncePerRequestFilter implements Ordered {

    private final NodeApiKeyPolicy policy;

    public NodeApiKeyServletFilter(NodeProperties properties) {
        this.policy = new NodeApiKeyPolicy(properties);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws IOException, ServletException {
        // An INCLUDE dispatch keeps the original request URI; its target is in the include attribute. A FORWARD dispatch already
        // reports its target as the request URI.
        Object includeUri = request.getDispatcherType() == DispatcherType.INCLUDE ? request.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI) : null;
        String rawPath = includeUri instanceof String uri ? uri : request.getRequestURI();
        // The ambiguity check runs first so RequestPath only ever parses a well-formed path.
        NodeApiKeyPolicy.Decision decision = NodeApiKeyPolicy.isAmbiguous(rawPath)
                ? NodeApiKeyPolicy.Decision.BAD_REQUEST
                : policy.decide(rawPath, RequestPath.parse(rawPath, request.getContextPath()).pathWithinApplication(),
                        request.getHeader(NodeApiKeyPolicy.API_KEY_HEADER));

        switch (decision) {
            case ALLOW -> {
                // Decide every internal FORWARD / INCLUDE again on its own target: a public path must not hand the request on to a
                // protected handler. Without this, OncePerRequestFilter would let nested dispatches through as "already filtered".
                // ASYNC / ERROR dispatches of an admitted request are still skipped (OncePerRequestFilter defaults).
                request.removeAttribute(getAlreadyFilteredAttributeName());
                filterChain.doFilter(request, response);
            }
            case BAD_REQUEST -> response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            case UNAUTHORIZED -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        }
    }

    @Override
    public int getOrder() {
        return NodeApiKeyPolicy.FILTER_ORDER;
    }
}
