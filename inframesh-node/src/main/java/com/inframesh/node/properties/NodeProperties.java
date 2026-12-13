package com.inframesh.node.properties;

import com.inframesh.node.enums.NodeCapability;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Inbound HTTP request authentication and declared capabilities: {@code inframesh.node.*} (standard since 0.1.15) or
 * {@code infra.node.*} (compatibility alias), resolved per key - the standard key wins when set. The SDK auto-configuration
 * creates this bean; the {@code infra.node} annotation below only describes the alias keys for IDE metadata.
 *
 * @param apiKey       API key that every inbound HTTP request must present in {@code X-Infra-Api-Key}. Without it every
 *                     request is rejected with 401 (fail-closed).
 * @param capabilities optional request features this node's own runtime adapter really implements
 *                     ({@code infra.node.capabilities}, e.g. {@code STRUCTURED_OUTPUT_JSON_SCHEMA}); none by default.
 *                     Reported in health (DIRECT and OUTBOUND) and checked before an OUTBOUND Worker handler runs.
 *                     An unknown name fails startup.
 * @param publicPaths  optional Spring path patterns ({@code infra.node.public-paths}, e.g. {@code /actuator/health}) served
 *                     without the API key; none by default. Every other path - the SDK paths, future API versions and the
 *                     application's own endpoints - requires the key. A pattern that would expose {@code /api/**} fails startup.
 */
@ConfigurationProperties(prefix = "infra.node")
public record NodeProperties(
        UUID apiKey,
        Set<NodeCapability> capabilities,
        List<String> publicPaths
) {

    @ConstructorBinding
    public NodeProperties {
        capabilities = capabilities == null || capabilities.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(capabilities));
        publicPaths = publicPaths == null ? List.of() : List.copyOf(publicPaths);
    }

    public NodeProperties(UUID apiKey, Set<NodeCapability> capabilities) {
        this(apiKey, capabilities, List.of());
    }

    public NodeProperties(UUID apiKey) {
        this(apiKey, Set.of(), List.of());
    }
}
