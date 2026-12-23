package com.inframesh.node.connection;

import com.inframesh.node.enums.NodeConnectionMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.UUID;

/**
 * Configuration for how this node (Worker or Router) communicates with
 * InfraMesh Console ({@code inframesh.node.*}), independent of the
 * {@code infra.node.*} properties used to authenticate inbound DIRECT requests.
 */
@ConfigurationProperties(prefix = "inframesh.node")
public class NodeConnectionProperties {

    /**
     * How this node communicates with Console. Defaults to {@code DIRECT} so
     * existing nodes are unaffected unless explicitly opted in.
     */
    private NodeConnectionMode connectionMode = NodeConnectionMode.DIRECT;

    /**
     * Base URL of InfraMesh Console, e.g. {@code https://console.example.com}. Required
     * for OUTBOUND. {@code http}/{@code https} are mapped to {@code ws}/{@code wss};
     * {@code ws}/{@code wss} are used as-is.
     */
    private String consoleUrl;

    /**
     * Immutable nodeId issued at registration ({@code NodeRegistrationResponse.nodeId}).
     */
    private UUID nodeId;

    /**
     * Credential issued at registration. Never logged.
     */
    private String credential;

    /**
     * OUTBOUND connection settings. Only used when connection-mode is {@code OUTBOUND}.
     */
    private final Outbound outbound = new Outbound();

    public NodeConnectionMode getConnectionMode() {
        return connectionMode;
    }

    public void setConnectionMode(NodeConnectionMode connectionMode) {
        this.connectionMode = connectionMode;
    }

    public String getConsoleUrl() {
        return consoleUrl;
    }

    public void setConsoleUrl(String consoleUrl) {
        this.consoleUrl = consoleUrl;
    }

    public UUID getNodeId() {
        return nodeId;
    }

    public void setNodeId(UUID nodeId) {
        this.nodeId = nodeId;
    }

    public String getCredential() {
        return credential;
    }

    public void setCredential(String credential) {
        this.credential = credential;
    }

    public Outbound getOutbound() {
        return outbound;
    }

    public static class Outbound {

        /**
         * Interval between HEARTBEAT messages sent to Console while connected.
         */
        private Duration heartbeatInterval = Duration.ofSeconds(10);

        /**
         * Interval between HEALTH messages (node runtime health, {@code NodeHealthResponse}) sent to
         * Console while connected. Independent of the heartbeat: a HEARTBEAT only says the connection
         * is alive, HEALTH says how the node itself is doing ({@code CONNECTED != HEALTHY}).
         */
        private Duration healthInterval = Duration.ofSeconds(30);

        /**
         * Maximum time without any frame from Console (a Pong to the WebSocket Ping sent with every
         * HEARTBEAT, or any message) before the connection is treated as lost: it is aborted and the
         * normal reconnect / backoff path runs (same nodeId and credential, no re-registration).
         * Catches a Console that keeps the TCP connection open but no longer processes it - a paused or
         * frozen process, or an Active-Passive Console that lost its role but has not closed yet.
         * Checked on each heartbeat, so detection takes up to {@code responseTimeout + heartbeatInterval}.
         * Default 30s = 3 heartbeats (Console's own heartbeat-timeout default is also 30s). {@code 0} disables
         * the check (0.1.12 behavior). Since 0.1.13. Since 0.1.15 it also bounds the opening handshake.
         */
        private Duration responseTimeout = Duration.ofSeconds(30);

        /**
         * Name of a Spring Boot SSL bundle ({@code spring.ssl.bundle.*}) used for this connection's TLS only: its trust
         * material verifies Console (or the reverse proxy in front of it, e.g. a private CA) and its key material, if
         * any, is the client certificate presented for mutual TLS. Not set (default): the JVM default TLS settings, as
         * before. An unknown bundle name, a bundle with {@code options} (ciphers / enabled protocols) or a non-TLS
         * {@code console-url} fails startup - the setting is never silently ignored. Hostname and certificate
         * verification stay on. The bundle is read once at startup: a changed certificate takes effect when the node
         * restarts ({@code reload-on-update} does not apply to this connection). Since 0.1.15.
         */
        private String sslBundle;

        /**
         * Reconnect backoff settings (exponential backoff with jitter).
         */
        private final Reconnect reconnect = new Reconnect();

        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        public Duration getHealthInterval() {
            return healthInterval;
        }

        public void setHealthInterval(Duration healthInterval) {
            this.healthInterval = healthInterval;
        }

        public Duration getResponseTimeout() {
            return responseTimeout;
        }

        public void setResponseTimeout(Duration responseTimeout) {
            this.responseTimeout = responseTimeout;
        }

        public String getSslBundle() {
            return sslBundle;
        }

        public void setSslBundle(String sslBundle) {
            this.sslBundle = sslBundle;
        }

        public Reconnect getReconnect() {
            return reconnect;
        }

        public static class Reconnect {

            /**
             * Minimum delay before a reconnect attempt, and the base of the exponential backoff. Every reconnect waits a
             * random delay of at least this - the first one up to twice this (capped at {@code max-delay}).
             */
            private Duration initialDelay = Duration.ofSeconds(1);

            /**
             * Upper bound of the reconnect delay.
             */
            private Duration maxDelay = Duration.ofSeconds(30);

            /**
             * Delay before retrying after Console rejected this node's credential (close 4002 revoked / 4003 expired,
             * or handshake HTTP 401), plus up to 10% jitter. Such a rejection does not recover by retrying quickly -
             * the credential read at startup stays the same - so the node retries rarely instead of every few seconds.
             * Also the upper bound of an honored HTTP 429 {@code Retry-After}. A value shorter than {@code max-delay}
             * (including zero or negative) is raised to {@code max-delay}, so a rejected node never retries faster than the
             * normal backoff does.
             */
            private Duration credentialFailureDelay = Duration.ofMinutes(5);

            public Duration getInitialDelay() {
                return initialDelay;
            }

            public void setInitialDelay(Duration initialDelay) {
                this.initialDelay = initialDelay;
            }

            public Duration getMaxDelay() {
                return maxDelay;
            }

            public void setMaxDelay(Duration maxDelay) {
                this.maxDelay = maxDelay;
            }

            public Duration getCredentialFailureDelay() {
                return credentialFailureDelay;
            }

            public void setCredentialFailureDelay(Duration credentialFailureDelay) {
                this.credentialFailureDelay = credentialFailureDelay;
            }
        }
    }
}
