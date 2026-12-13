package com.inframesh.node.autoconfigure;

import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.ConfigurationPropertyState;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Binds {@link NodeProperties} from the standard prefix {@code inframesh.node} with {@code infra.node} as a compatibility alias
 * (since 0.1.15), deciding <b>per key</b> ({@code api-key}, {@code capabilities}, {@code public-paths}):
 * <ol>
 *     <li>the standard key is used when it is present in any property source - even when its value is empty;</li>
 *     <li>otherwise the alias key;</li>
 *     <li>otherwise the default (no key - every request is rejected, no capabilities, no public paths).</li>
 * </ol>
 * "Present" means set at all, so an empty standard value is not replaced by the alias (an empty {@code api-key} still rejects every
 * request). When both are set to different values the standard one wins with a WARN naming the key only - never a value. This ordering
 * is per key and comes before property-source precedence: a standard key in {@code application.yml} wins over an alias key in an
 * environment variable.
 */
final class NodePropertiesBinder {

    static final String STANDARD_PREFIX = "inframesh.node";
    static final String ALIAS_PREFIX = "infra.node";

    private static final Logger log = LoggerFactory.getLogger(NodePropertiesBinder.class);

    private NodePropertiesBinder() {
    }

    /** The properties the node runs with. {@code report} logs conflicts / alias use (once, from the bean - not from conditions). */
    static NodeProperties bind(Environment environment, boolean report) {
        Resolver resolver = new Resolver(environment, report);
        NodeProperties properties = new NodeProperties(
                resolver.resolve("api-key", Bindable.of(UUID.class), null),
                resolver.resolve("capabilities", Bindable.setOf(NodeCapability.class), Set.of()),
                resolver.resolve("public-paths", Bindable.listOf(String.class), List.of()));
        if (report && !resolver.aliasKeys.isEmpty()) {
            log.info("Using {}.* for {} - the standard prefix is {}.* ({}.* stays supported as an alias)",
                    ALIAS_PREFIX, resolver.aliasKeys, STANDARD_PREFIX, ALIAS_PREFIX);
        }
        return properties;
    }

    private static final class Resolver {

        private final Binder binder;
        private final Iterable<ConfigurationPropertySource> sources;
        private final boolean report;
        private final List<String> aliasKeys = new ArrayList<>();

        Resolver(Environment environment, boolean report) {
            this.binder = Binder.get(environment);
            this.sources = ConfigurationPropertySources.get(environment);
            this.report = report;
        }

        <T> T resolve(String key, Bindable<T> type, T absent) {
            ConfigurationPropertyName standard = ConfigurationPropertyName.of(STANDARD_PREFIX + "." + key);
            ConfigurationPropertyName alias = ConfigurationPropertyName.of(ALIAS_PREFIX + "." + key);
            BindResult<T> standardValue = binder.bind(standard, type);
            BindResult<T> aliasValue = binder.bind(alias, type);
            boolean aliasPresent = aliasValue.isBound() || isSet(alias);
            if (standardValue.isBound() || isSet(standard)) {
                T value = standardValue.orElse(absent);
                if (report && aliasPresent && !Objects.equals(value, aliasValue.orElse(absent))) {
                    log.warn("{} and {} are both set to different values - using {}", standard, alias, standard);
                }
                return value;
            }
            if (aliasPresent) {
                aliasKeys.add(key);
                return aliasValue.orElse(absent);
            }
            return absent;
        }

        // A value that bound is set; this also finds a key set to an empty value (which binds to nothing), as a single value or as
        // list / map elements, in any property source. Indexed environment variables (INFRAMESH_NODE_CAPABILITIES_0) are found by binding.
        private boolean isSet(ConfigurationPropertyName name) {
            for (ConfigurationPropertySource source : sources) {
                if (source.getConfigurationProperty(name) != null || source.containsDescendantOf(name) == ConfigurationPropertyState.PRESENT) {
                    return true;
                }
            }
            return false;
        }
    }
}
