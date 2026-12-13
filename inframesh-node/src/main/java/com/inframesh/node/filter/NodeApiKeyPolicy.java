package com.inframesh.node.filter;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.properties.NodeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Inbound HTTP authentication shared by the Servlet and WebFlux filters, so both stacks decide the same way.
 * <ul>
 *     <li>Fail-closed: every request needs {@code X-Infra-Api-Key} - the SDK paths, any future API version and the
 *     application's own endpoints. Only {@code infra.node.public-paths} are served without it.</li>
 *     <li>Public paths are matched with Spring's {@link PathPattern} on the parsed path within the application - the same
 *     segment decoding the handler mapping uses - so the filter and the controller see the same path.</li>
 *     <li>Ambiguous paths are rejected with 400 before anything else, whatever the key: percent-encoded ASCII (e.g. an encoded
 *     letter, slash, dot or percent), backslashes, {@code ;} path parameters, empty / dot segments and control characters.
 *     Non-ASCII UTF-8 (percent-encoded bytes &gt;= 0x80) stays allowed.</li>
 *     <li>The key is compared in constant time; it is never logged or echoed.</li>
 * </ul>
 */
public final class NodeApiKeyPolicy {

    /** Header carrying the node API key. */
    public static final String API_KEY_HEADER = "X-Infra-Api-Key";

    /** Filter order: ahead of the application's own filters and Spring Security (-100). */
    public static final int FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    enum Decision { ALLOW, UNAUTHORIZED, BAD_REQUEST }

    private static final Logger log = LoggerFactory.getLogger(NodeApiKeyPolicy.class);

    private static final List<String> SDK_PATHS = List.of(NodeEndpoints.HEALTH, NodeEndpoints.INVOKE, NodeEndpoints.STREAM,
            NodeEndpoints.ROUTE, NodeEndpoints.ROUTE_CANCEL, NodeEndpoints.INVOKE_V2, NodeEndpoints.STREAM_V2, NodeEndpoints.ROUTE_V2,
            NodeEndpoints.INVOKE_V3, NodeEndpoints.STREAM_V3);

    private final byte[] expectedKey;
    private final List<PathPattern> publicPaths;

    public NodeApiKeyPolicy(NodeProperties properties) {
        this.expectedKey = properties.apiKey() == null ? null : properties.apiKey().toString().getBytes(StandardCharsets.UTF_8);
        this.publicPaths = properties.publicPaths().stream().map(NodeApiKeyPolicy::parsePublicPath).toList();
        if (expectedKey == null) {
            log.warn("inframesh.node.api-key (or infra.node.api-key) is not set - every inbound HTTP request to this node is rejected with 401.");
        }
    }

    private static PathPattern parsePublicPath(String pattern) {
        if (pattern == null || pattern.isBlank() || !pattern.startsWith("/")) {
            throw new IllegalArgumentException("public-paths entries must be absolute path patterns: '" + pattern + "'");
        }
        PathPattern parsed = PathPatternParser.defaultInstance.parse(pattern);
        // The node API is everything under /api - SDK paths, every API version, present or future. A pattern whose first segment
        // can match "api" (a literal, a wildcard, a variable or a catch-all) could open some of it, so it is refused outright.
        int end = pattern.indexOf('/', 1);
        String firstSegment = end < 0 ? pattern : pattern.substring(0, end);
        boolean firstSegmentMatchesApi = firstSegment.startsWith("/**") || firstSegment.startsWith("/{*")
                || PathPatternParser.defaultInstance.parse(firstSegment).matches(PathContainer.parsePath("/api"));
        if (firstSegmentMatchesApi || SDK_PATHS.stream().anyMatch(path -> parsed.matches(PathContainer.parsePath(path)))) {
            throw new IllegalArgumentException("public-paths must not expose the node API (/api/**): '" + pattern + "'");
        }
        return parsed;
    }

    /**
     * @param rawPath               the request path exactly as received (not decoded / normalized)
     * @param pathWithinApplication the path as Spring parses it for handler mapping (context path removed)
     * @param apiKeyHeader          the {@code X-Infra-Api-Key} header value, or null
     */
    Decision decide(String rawPath, PathContainer pathWithinApplication, String apiKeyHeader) {
        if (isAmbiguous(rawPath)) {
            return Decision.BAD_REQUEST;
        }
        if (keyMatches(apiKeyHeader)) {
            return Decision.ALLOW;
        }
        return isPublic(pathWithinApplication) ? Decision.ALLOW : Decision.UNAUTHORIZED;
    }

    private boolean isPublic(PathContainer path) {
        for (PathPattern pattern : publicPaths) {
            if (pattern.matches(path)) {
                return true;
            }
        }
        return false;
    }

    boolean keyMatches(String apiKeyHeader) {
        if (expectedKey == null || apiKeyHeader == null || apiKeyHeader.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(expectedKey, apiKeyHeader.getBytes(StandardCharsets.UTF_8));
    }

    static boolean isAmbiguous(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.charAt(0) != '/') {
            return true;
        }
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\\' || c == ';') {
                return true;
            }
            if (c == '%') {
                // Percent-encoded ASCII has an unencoded form; sending it encoded only makes the path ambiguous.
                if (i + 2 >= rawPath.length() || Character.digit(rawPath.charAt(i + 1), 16) < 0 || Character.digit(rawPath.charAt(i + 2), 16) < 0
                        || Character.digit(rawPath.charAt(i + 1), 16) < 8) {
                    return true;
                }
                i += 2;
            }
        }
        // Empty segments (//) and dot segments (/./, /../), including a trailing one.
        String[] segments = rawPath.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.equals(".") || segment.equals("..") || (segment.isEmpty() && i < segments.length - 1)) {
                return true;
            }
        }
        return false;
    }
}
