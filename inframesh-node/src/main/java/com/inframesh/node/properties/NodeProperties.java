package com.inframesh.node.properties;

import com.inframesh.node.enums.NodeCapability;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * Inbound DIRECT request authentication and declared capabilities ({@code infra.node.*}).
 *
 * @param apiKey       API key that inbound DIRECT requests must present to this node
 * @param capabilities optional request features this node's own runtime adapter really implements
 *                     ({@code infra.node.capabilities}, e.g. {@code STRUCTURED_OUTPUT_JSON_SCHEMA}); none by default.
 *                     Reported in health (DIRECT and OUTBOUND) and checked before an OUTBOUND Worker handler runs.
 *                     An unknown name fails startup.
 */
@ConfigurationProperties(prefix = "infra.node")
public record NodeProperties(
        UUID apiKey,
        Set<NodeCapability> capabilities
) {

    @ConstructorBinding
    public NodeProperties {
        capabilities = capabilities == null || capabilities.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(capabilities));
    }

    public NodeProperties(UUID apiKey) {
        this(apiKey, Set.of());
    }
}
