package com.inframesh.node.connection;

import com.inframesh.node.dto.NodeHealthResponse;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.connection.NodeHeartbeat;
import com.inframesh.node.dto.connection.NodeRequestStatusQuery;
import com.inframesh.node.dto.connection.NodeRequestStatusReport;
import com.inframesh.node.dto.connection.NodeRequestStatusReport.RequestStatus;
import com.inframesh.node.dto.connection.NodeRequestsEnded;
import com.inframesh.node.dto.connection.NodeRequestsEndedAck;
import com.inframesh.node.dto.worker.DirectCallStatusResponse.Status;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.NodeConnectionState;
import com.inframesh.node.enums.NodeMessageType;
import com.inframesh.node.enums.NodeRequestOutcome;
import com.inframesh.node.monitor.ActiveRequestCounter;
import com.inframesh.node.worker.TrackedCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * WebSocket-based {@link OutboundNodeConnection} maintaining a persistent
 * connection from this node (Worker or Router) to InfraMesh Console.
 *
 * Owns every piece of connection infrastructure so node implementations do not:
 * handshake authentication headers, heartbeat, HEALTH reporting, reconnect with
 * exponential backoff + jitter, graceful shutdown, {@link NodeEnvelope} (de)serialization,
 * and dispatch of inbound messages to {@link NodeRequestHandler} /
 * {@link NodeStreamRequestHandler} / {@link NodeMessageHandler}. It never
 * interprets business payloads.
 *
 * It also keeps {@link ActiveRequestCounter} for the inference it runs: a
 * handler serving {@code WorkerRequest} is counted from the moment it starts
 * until it returns (REQUEST) or its stream ends (STREAM_REQUEST). Handlers for
 * any other payload - a Router's routing decisions - are never counted.
 *
 * Registered as a {@link SmartLifecycle} bean so Spring starts it once the
 * application context is up and stops it - in the order required by the
 * outbound protocol: forbid further reconnects, cancel any pending reconnect,
 * stop the heartbeat and HEALTH reporting, then close the socket - during
 * application shutdown.
 *
 * HEARTBEAT and HEALTH are deliberately separate: HEARTBEAT only proves the
 * connection is alive, HEALTH carries the node's runtime health
 * ({@link NodeHealthResponse}, the same payload DIRECT serves from
 * {@code GET /api/v1/health}) - {@code CONNECTED != HEALTHY}. Both are sent only
 * while CONNECTED and restart on every (re)connect. Their ACKs are delivered to
 * {@link NodeMessageHandler}s like any other non-REQUEST message and never change
 * connection state.
 *
 * A connection failure here never fails node startup or brings the process
 * down; it is only ever logged and retried.
 */
public class WebSocketOutboundNodeConnection implements OutboundNodeConnection, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WebSocketOutboundNodeConnection.class);

    static final String NODE_ID_HEADER = "X-Infra-Node-Id";
    static final String NODE_CREDENTIAL_HEADER = "X-Infra-Node-Credential";
    static final String CONNECT_PATH = "/ws/v1/nodes/connect";
    // Optional, diagnostic only (I3): Console logs it when it accepts the connection and never decides anything by it.
    static final String SDK_VERSION_HEADER = "X-Infra-Node-Sdk-Version";
    // null when the build-generated resource is missing or unreadable - the header is then left out; it never fails a connect.
    static final String SDK_VERSION = readSdkVersion();

    private static final TypeReference<NodeEnvelope<JsonNode>> ENVELOPE_TYPE = new TypeReference<>() {
    };

    private final NodeConnectionProperties properties;
    private final NodeRequestHandler<?, ?> requestHandler;
    private final List<NodeMessageHandler> messageHandlers;
    private final Supplier<NodeHealthResponse> healthSource;
    // Counts the REQUESTs being served; a detached counter nobody reads when they are not inference.
    private final ActiveRequestCounter requestCounter;
    private final ReconnectBackoff backoff;
    private final HttpClient httpClient;
    private final JsonMapper jsonMapper = JsonMapper.shared();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(daemonThreads("inframesh-outbound-connection"));
    // Health collection can block (CPU load is sampled over ~1s), so it runs on its own thread
    // and never delays heartbeats or reconnects on the connection scheduler.
    private final ScheduledExecutorService healthScheduler =
            Executors.newSingleThreadScheduledExecutor(daemonThreads("inframesh-outbound-health"));
    // Inbound messages are handled on a separate executor - a REQUEST (inference, routing decision)
    // can take long, and blocking the java.net.http.WebSocket listener thread would also delay
    // heartbeats, other REQUESTs and connection events. One thread per in-flight message, so no
    // pool size to tune (the SDK targets Java 17, so no virtual threads here).
    private final ExecutorService messageExecutor =
            Executors.newCachedThreadPool(daemonThreads("inframesh-outbound-request-"));
    // java.net.http.WebSocket does not allow a new sendText before the previous one completed -
    // heartbeat and RESPONSE sends can race from different threads, so every send is serialized
    // on this lock.
    private final Object sendLock = new Object();
    // null unless a NodeStreamRequestHandler is configured; STREAM_REQUEST/CANCEL then go to
    // NodeMessageHandlers only.
    private final OutboundStreamRegistry<?, ?> streams;
    // null unless a NodeRequestHandler is configured (REQUESTs are then rejected with an ERROR).
    private final OutboundRequestRegistry requests;
    // Ended inference requests Console may not know about - reported after a reconnect.
    private final EndedRequests endedRequests = new EndedRequests();
    // Inference requests taken whose end has not gone through requestEnded() yet, of every connection: a cancelled one, or one of a lost
    // connection, stays until its work is really over. This is what REQUEST_STATUS is answered from.
    private final Map<String, TrackedCall> unended = new ConcurrentHashMap<>();
    private static final long SHUTDOWN_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final AtomicReference<NodeConnectionState> state =
            new AtomicReference<>(NodeConnectionState.DISCONNECTED);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean reconnectPending = new AtomicBoolean(false);

    private volatile WebSocket webSocket;
    private volatile ScheduledFuture<?> heartbeatTask;
    // Last time (System.nanoTime) any frame arrived from Console on the current connection - text, Ping or Pong.
    private volatile long lastInboundNanos;
    private volatile ScheduledFuture<?> healthTask;
    private volatile ScheduledFuture<?> reconnectTask;
    private volatile long lastReconnectDelayMillis = -1;

    public WebSocketOutboundNodeConnection(NodeConnectionProperties properties) {
        this(properties, null, List.of());
    }

    /**
     * @param requestHandler  serves REQUESTs received over this connection; {@code null} if this node
     *                        does not serve requests over OUTBOUND (REQUESTs are then rejected with an
     *                        ERROR rather than silently ignored, so Console does not wait for a timeout).
     * @param messageHandlers receive every inbound envelope other than REQUEST (and STREAM_REQUEST,
     *                        when a {@link NodeStreamRequestHandler} serves it).
     */
    public WebSocketOutboundNodeConnection(NodeConnectionProperties properties,
                                           NodeRequestHandler<?, ?> requestHandler,
                                           List<NodeMessageHandler> messageHandlers) {
        this(properties, requestHandler, messageHandlers, null);
    }

    /**
     * @param healthSource collects this node's runtime health for periodic HEALTH messages;
     *                     {@code null} disables HEALTH reporting (the connection still heartbeats).
     */
    public WebSocketOutboundNodeConnection(NodeConnectionProperties properties,
                                           NodeRequestHandler<?, ?> requestHandler,
                                           List<NodeMessageHandler> messageHandlers,
                                           Supplier<NodeHealthResponse> healthSource) {
        this(properties, requestHandler, null, messageHandlers, healthSource, null);
    }

    /**
     * @param streamRequestHandler serves STREAM_REQUESTs received over this connection; {@code null}
     *                             leaves STREAM_REQUEST and CANCEL to {@code messageHandlers}.
     * @param activeRequestCounter counts the Worker inference requests ({@code WorkerRequest}) being
     *                             served by the two handlers; {@code null} disables counting.
     */
    public WebSocketOutboundNodeConnection(NodeConnectionProperties properties,
                                           NodeRequestHandler<?, ?> requestHandler,
                                           NodeStreamRequestHandler<?, ?> streamRequestHandler,
                                           List<NodeMessageHandler> messageHandlers,
                                           Supplier<NodeHealthResponse> healthSource,
                                           ActiveRequestCounter activeRequestCounter) {
        this(properties, requestHandler, streamRequestHandler, messageHandlers, healthSource, activeRequestCounter, null);
    }

    /**
     * @param sslContext TLS settings for this connection only - trust material for Console's certificate (e.g. a private
     *                   CA) and, for mutual TLS, the client certificate; {@code null} uses the JVM default, as the other
     *                   constructors do. Hostname and certificate verification stay on. Spring Boot applications set
     *                   {@code inframesh.node.outbound.ssl-bundle} instead. Since 0.1.15.
     */
    public WebSocketOutboundNodeConnection(NodeConnectionProperties properties,
                                           NodeRequestHandler<?, ?> requestHandler,
                                           NodeStreamRequestHandler<?, ?> streamRequestHandler,
                                           List<NodeMessageHandler> messageHandlers,
                                           Supplier<NodeHealthResponse> healthSource,
                                           ActiveRequestCounter activeRequestCounter,
                                           SSLContext sslContext) {
        // Only the SSLContext is replaced: no SSLParameters are set, so HttpClient keeps its HTTPS endpoint identification.
        this.httpClient = sslContext == null ? HttpClient.newHttpClient() : HttpClient.newBuilder().sslContext(sslContext).build();
        this.properties = properties;
        this.requestHandler = requestHandler;
        this.messageHandlers = List.copyOf(messageHandlers);
        this.healthSource = healthSource;
        this.requestCounter = requestHandler == null
                ? new ActiveRequestCounter()
                : inferenceCounter(activeRequestCounter, requestHandler.requestType());
        this.requests = requestHandler == null
                ? null
                : new OutboundRequestRegistry(this, requestHandler, messageExecutor, scheduler, requestCounter);
        this.streams = streamRequestHandler == null
                ? null
                : OutboundStreamRegistry.create(this, streamRequestHandler, messageExecutor,
                        inferenceCounter(activeRequestCounter, streamRequestHandler.requestType()));
        this.backoff = new ReconnectBackoff(
                properties.getOutbound().getReconnect().getInitialDelay(),
                properties.getOutbound().getReconnect().getMaxDelay());
    }

    // ------------------------------------------------------------------
    // OutboundNodeConnection
    // ------------------------------------------------------------------

    @Override
    public void connect() {
        shuttingDown.set(false);
        doConnect();
    }

    @Override
    public void disconnect() {
        shuttingDown.set(true);
        cancelReconnect();
        stopHeartbeat();
        stopHealthReporting();
        cancelStreams("outbound connection closed");
        cancelRequests(null, "outbound connection closed");
        awaitEnds();
        state.set(NodeConnectionState.DISCONNECTED);

        WebSocket ws = this.webSocket;
        this.webSocket = null;
        if (ws != null) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
        }
    }

    // While still connected: the ends of the requests just cancelled let Console return their slots. After the process is gone nobody can
    // report them, and Console would hold each slot for its whole grace period. Bounded - work that ignores the cancel does not hold up
    // the shutdown.
    private void awaitEnds() {
        long started = System.nanoTime();
        while (isConnected() && !unended.isEmpty() && System.nanoTime() - started < SHUTDOWN_WAIT_NANOS) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public boolean isConnected() {
        return state.get() == NodeConnectionState.CONNECTED;
    }

    /**
     * Package-private test seam exposing the current lifecycle state; not part
     * of the public {@link OutboundNodeConnection} contract.
     */
    NodeConnectionState currentState() {
        return state.get();
    }

    /**
     * Package-private test seam: number of reconnects scheduled since the last successful connect.
     */
    int reconnectAttempts() {
        return backoff.attempts();
    }

    /** Package-private test seam: the delay of the most recently scheduled reconnect, -1 if none was scheduled. */
    long lastReconnectDelayMillis() {
        return lastReconnectDelayMillis;
    }

    @Override
    public void send(NodeEnvelope<?> message) {
        WebSocket ws = this.webSocket;
        if (ws == null || state.get() != NodeConnectionState.CONNECTED) {
            log.debug("Skipping send, outbound connection not connected. type={}", message.type());
            return;
        }

        // join() waits for this send to complete before releasing the lock for the next one. AU-09: the wait is bounded by
        // response-timeout - a Console that accepts the connection but never drains it used to block this send (and, waiting for this
        // lock, the heartbeat on the single connection scheduler, so the response-timeout check and request deadline timers) forever.
        // Past the bound the connection is aborted and the normal disconnect / reconnect path runs. response-timeout 0 keeps the old,
        // unbounded wait. join() is kept (not an interruptible get): an interrupted request thread must not release the lock while its
        // send is still in progress.
        synchronized (sendLock) {
            try {
                CompletableFuture<WebSocket> sending = ws.sendText(jsonMapper.writeValueAsString(message), true);
                Duration bound = properties.getOutbound().getResponseTimeout();
                if (bound != null && !bound.isZero() && !bound.isNegative()) {
                    sending = sending.orTimeout(bound.toMillis(), TimeUnit.MILLISECONDS);
                }
                sending.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof TimeoutException) {
                    log.warn("Could not send to InfraMesh Console within {}ms - closing the connection and reconnecting. type={}",
                            properties.getOutbound().getResponseTimeout().toMillis(), message.type());
                    ws.abort();
                    handleDisconnected(ws);
                } else {
                    log.warn("Failed to send message over outbound connection, type={}", message.type(), e);
                }
            } catch (RuntimeException e) {
                log.warn("Failed to send message over outbound connection, type={}", message.type(), e);
            }
        }
    }

    // ------------------------------------------------------------------
    // SmartLifecycle
    // ------------------------------------------------------------------

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            // Once per start, not per reconnect (reconnects go through connect() only).
            String warning = plaintextConsoleUrlWarning(properties.getConsoleUrl());
            if (warning != null) {
                log.warn(warning);
            }
            connect();
        }
    }

    /**
     * A warning when console-url is plaintext (http / ws) to a host other than loopback, else {@code null}. Plaintext stays
     * allowed (internal networks, a TLS-terminating proxy in front of the node). The message carries only scheme, host and port -
     * never user info, path or query. Host names are not resolved: only "localhost" and loopback literals count as loopback.
     */
    static String plaintextConsoleUrlWarning(String consoleUrl) {
        if (consoleUrl == null) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(consoleUrl.trim());
        } catch (IllegalArgumentException e) {
            return null; // buildConnectUri reports an invalid URL
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        String host = uri.getHost();
        if (!scheme.equals("http") && !scheme.equals("ws") || host == null || isLoopbackHost(host)) {
            return null;
        }
        return "inframesh.node.console-url uses plaintext " + scheme + " to " + host + (uri.getPort() == -1 ? "" : ":" + uri.getPort())
                + " - the node credential, prompts and responses are not encrypted. Use https / wss, or keep this to a trusted network.";
    }

    private static boolean isLoopbackHost(String host) {
        String h = host.toLowerCase(java.util.Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h.equals("localhost") || h.endsWith(".localhost") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1") || h.matches("127(\\.\\d{1,3}){3}");
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    @Override
    public void stop(Runnable callback) {
        if (running.compareAndSet(true, false)) {
            log.info("Shutting down InfraMesh outbound connection, nodeId={}", properties.getNodeId());
            disconnect();
            scheduler.shutdownNow();
            // Not shutdownNow(): interrupting an in-flight CPU sample only produces a noisy warning.
            // Periodic tasks are dropped on shutdown, and a report still being collected finds the
            // connection DISCONNECTED and is never sent.
            healthScheduler.shutdown();
            messageExecutor.shutdownNow();
        }
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    // ------------------------------------------------------------------
    // Connect / reconnect
    // ------------------------------------------------------------------

    private void doConnect() {
        if (shuttingDown.get()) {
            return;
        }
        if (!connecting.compareAndSet(false, true)) {
            log.debug("Connect already in progress, skipping duplicate attempt");
            return;
        }

        try {
            log.info("Connecting to InfraMesh Console, nodeId={}", properties.getNodeId());

            // The credential travels only in this handshake header - never in the URL, an
            // envelope, a heartbeat payload, a log line or an exception message.
            WebSocket.Builder handshake = httpClient.newWebSocketBuilder()
                    .header(NODE_ID_HEADER, String.valueOf(properties.getNodeId()))
                    .header(NODE_CREDENTIAL_HEADER, properties.getCredential());
            if (streams != null && streams.answersCancels()) {
                handshake.subprotocols(NodeRequestsEnded.SUBPROTOCOL_V2, NodeRequestsEnded.SUBPROTOCOL);
            } else {
                // v2 promises an answer to every cancelled stream, and Console holds the slot until it comes. Nobody here would give it:
                // streams are left to NodeMessageHandlers, or their handler does not take a WorkerRequest.
                handshake.subprotocols(NodeRequestsEnded.SUBPROTOCOL);
            }
            if (SDK_VERSION != null) {
                handshake.header(SDK_VERSION_HEADER, SDK_VERSION);
            }
            // Without it the JDK waits forever: a Console host that still accepts TCP but answers nothing (suspended VM, dead peer behind
            // a proxy) would keep this node from ever reaching the next active Console.
            Duration handshakeTimeout = properties.getOutbound().getResponseTimeout();
            if (handshakeTimeout != null && !handshakeTimeout.isZero() && !handshakeTimeout.isNegative()) {
                handshake.connectTimeout(handshakeTimeout);
            }
            handshake.buildAsync(buildConnectUri(), new ConnectionListener())
                    .whenComplete((ws, error) -> {
                        connecting.set(false);
                        if (error != null) {
                            log.warn("Failed to connect to InfraMesh Console: {}", error.toString());
                            handleDisconnected(null, ReconnectPolicy.fromHandshakeFailure(error, Instant.now()));
                        }
                    });
        } catch (RuntimeException e) {
            connecting.set(false);
            log.warn("Failed to initiate connection to InfraMesh Console: {}", e.toString());
            handleDisconnected(null, ReconnectPolicy.Signal.transientLoss("connect failure"));
        }
    }

    /**
     * Handles loss of the connection (or a failed handshake, {@code source == null}).
     *
     * onClose, onError and a failed handshake can all report the same loss, possibly at once;
     * scheduleReconnect's CAS guard ensures only one reconnect task results, and the losers leave
     * the winner's RECONNECTING state alone. An event from a connection that is not the current
     * one ({@code source} is not the current socket - including while a reconnect handshake is in
     * flight and there is no current socket) is ignored: it cannot tear down the live connection or
     * schedule a second reconnect next to the one in progress. Only the current socket's loss, or a
     * failed handshake ({@code source == null}), is handled.
     */
    void handleDisconnected(WebSocket source) {
        handleDisconnected(source, ReconnectPolicy.Signal.transientLoss("connection lost"));
    }

    /**
     * As {@link #handleDisconnected(WebSocket)}, with the signal that decides how to reconnect ({@link ReconnectPolicy}).
     * The stale-event check comes first, so a late 4000 / 4002 / 4003 of an older connection never stops or delays the
     * current one.
     */
    void handleDisconnected(WebSocket source, ReconnectPolicy.Signal signal) {
        WebSocket current = this.webSocket;
        if (source != null && source != current) {
            log.debug("Ignoring disconnect event from a replaced connection");
            return;
        }

        stopHeartbeat();
        stopHealthReporting();
        webSocket = null;
        // Their chunks have nowhere to go: Console already failed these streams with the connection.
        cancelStreams("outbound connection lost");
        // Same for REQUESTs that arrived on the lost connection; a handler already running stays tracked
        // until it returns; its final message is dropped (sendIfSameConnection) and only its end is reported (requestEnded).
        WebSocket lost = source != null ? source : current;
        if (lost != null) {
            cancelRequests(lost, "outbound connection lost");
        }
        log.info("Disconnected from InfraMesh Console ({})", signal.description());
        scheduleReconnect(signal);
    }

    private void scheduleReconnect(ReconnectPolicy.Signal signal) {
        if (shuttingDown.get()) {
            state.set(NodeConnectionState.DISCONNECTED);
            return;
        }
        if (signal.kind() == ReconnectPolicy.Kind.REPLACED) {
            // Only the current socket reaches here (stale events were dropped above). Another process now holds this
            // node identity; reconnecting would take the connection back and forth between the two.
            state.set(NodeConnectionState.DISCONNECTED);
            log.error("InfraMesh Console replaced this connection with a newer one of the same node ({}) - not reconnecting. "
                    + "Another process is running with this node's identity; stop it, or restart this one to take over again. nodeId={}",
                    signal.description(), properties.getNodeId());
            return;
        }
        if (!reconnectPending.compareAndSet(false, true)) {
            return;
        }

        state.set(NodeConnectionState.RECONNECTING);
        Duration credentialFailureDelay = properties.getOutbound().getReconnect().getCredentialFailureDelay();
        Duration maxDelay = properties.getOutbound().getReconnect().getMaxDelay();
        long delayMillis = switch (signal.kind()) {
            case CREDENTIAL -> ReconnectPolicy.credentialRetryMillis(credentialFailureDelay, maxDelay);
            case RATE_LIMITED -> ReconnectPolicy.rateLimitedMillis(backoff.nextDelayMillis(), signal.retryAfterMillis(), credentialFailureDelay, maxDelay);
            default -> backoff.nextDelayMillis();
        };
        lastReconnectDelayMillis = delayMillis;
        if (signal.kind() == ReconnectPolicy.Kind.CREDENTIAL) {
            // The credential is read once at startup: retrying only helps if Console accepts it again. Otherwise issue a
            // new credential in Console, put it in this node's settings and restart the node.
            log.error("InfraMesh Console rejected this node's credential ({}) - retrying in {}ms. If it was revoked or has expired, "
                    + "issue a new credential in Console, update inframesh.node.credential and restart this node. nodeId={}",
                    signal.description(), delayMillis, properties.getNodeId());
        } else {
            log.info("Scheduling reconnect to InfraMesh Console in {}ms ({})", delayMillis, signal.description());
        }
        reconnectTask = scheduler.schedule(this::attemptReconnect, delayMillis, TimeUnit.MILLISECONDS);
    }

    private void attemptReconnect() {
        reconnectPending.set(false);
        reconnectTask = null;
        if (shuttingDown.get()) {
            return;
        }

        // Same nodeId/credential as the initial connect - a reconnect never re-registers the node.
        log.info("Reconnecting to InfraMesh Console, nodeId={}", properties.getNodeId());
        doConnect();
    }

    private void cancelReconnect() {
        reconnectPending.set(false);
        ScheduledFuture<?> task = reconnectTask;
        if (task != null) {
            task.cancel(false);
            reconnectTask = null;
        }
    }

    static String readSdkVersion() {
        try (InputStream in = WebSocketOutboundNodeConnection.class.getResourceAsStream("sdk-version.properties")) {
            if (in == null) {
                return null;
            }
            Properties resource = new Properties();
            resource.load(in);
            String version = resource.getProperty("version");
            // An unexpanded "${version}" (resources copied without the build) is no version.
            return version != null && version.matches("[0-9A-Za-z.+-]{1,64}") ? version : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private URI buildConnectUri() {
        URI base = URI.create(properties.getConsoleUrl());
        String scheme = switch (base.getScheme()) {
            case "http" -> "ws";
            case "https" -> "wss";
            case "ws", "wss" -> base.getScheme();
            default -> throw new IllegalStateException("Unsupported console-url scheme: " + base.getScheme());
        };

        try {
            return new URI(scheme, base.getUserInfo(), base.getHost(), base.getPort(), CONNECT_PATH, null, null);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Invalid inframesh.node.console-url: " + properties.getConsoleUrl(), e);
        }
    }

    // ------------------------------------------------------------------
    // Heartbeat
    // ------------------------------------------------------------------

    private void startHeartbeat() {
        stopHeartbeat();
        long intervalMillis = properties.getOutbound().getHeartbeatInterval().toMillis();
        heartbeatTask = scheduler.scheduleAtFixedRate(
                this::sendHeartbeat, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    private void stopHeartbeat() {
        ScheduledFuture<?> task = heartbeatTask;
        if (task != null) {
            task.cancel(false);
            heartbeatTask = null;
        }
    }

    // Every heartbeat also sends a standard WebSocket Ping (Console's container answers it with a Pong - no new
    // InfraMesh message). Console sends nothing on an idle connection otherwise, so without the Pong a Console that
    // still holds the TCP connection but no longer runs (paused / frozen process) looked connected forever (0.1.12).
    // No frame for responseTimeout -> abort and take the normal disconnect / reconnect path.
    private void sendHeartbeat() {
        if (state.get() != NodeConnectionState.CONNECTED) {
            return;
        }
        WebSocket current = webSocket;
        Duration timeout = properties.getOutbound().getResponseTimeout();
        if (current != null && timeout != null && !timeout.isZero() && !timeout.isNegative()
                && System.nanoTime() - lastInboundNanos > timeout.toNanos()) {
            log.warn("No response from InfraMesh Console for more than {}ms - closing the connection and reconnecting", timeout.toMillis());
            current.abort();
            handleDisconnected(current);
            return;
        }
        send(newEnvelope(NodeMessageType.HEARTBEAT, null, new NodeHeartbeat()));
        if (current != null) {
            try {
                // A Ping still outstanding (IllegalStateException) or a closed output just skips this round.
                current.sendPing(ByteBuffer.allocate(0)).exceptionally(error -> null);
            } catch (RuntimeException e) {
                log.debug("Ping not sent: {}", e.toString());
            }
        }
    }

    // ------------------------------------------------------------------
    // Health reporting
    // ------------------------------------------------------------------

    // The first HEALTH goes out right after (re)connect so Console does not wait a full interval
    // to learn the node's runtime health.
    private void startHealthReporting() {
        stopHealthReporting();
        Duration interval = properties.getOutbound().getHealthInterval();
        if (healthSource == null || interval == null || interval.isZero() || interval.isNegative()) {
            return;
        }
        long intervalMillis = interval.toMillis();
        healthTask = healthScheduler.scheduleAtFixedRate(
                this::sendHealth, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    private void stopHealthReporting() {
        ScheduledFuture<?> task = healthTask;
        if (task != null) {
            task.cancel(false);
            healthTask = null;
        }
    }

    private void sendHealth() {
        if (state.get() != NodeConnectionState.CONNECTED) {
            return;
        }

        NodeHealthResponse health;
        try {
            health = withRequestStatus(healthSource.get());
        } catch (RuntimeException e) {
            // A failing collector must not cancel the periodic task (an exception escaping
            // scheduleAtFixedRate would) - skip this report and try again next interval.
            log.warn("Failed to collect node health, skipping HEALTH report: {}", e.toString());
            return;
        }

        // send() re-checks the state, so a report collected while the connection dropped is skipped.
        send(newEnvelope(NodeMessageType.HEALTH, null, health));
    }

    <T> NodeEnvelope<T> newEnvelope(NodeMessageType type, String requestId, T payload) {
        return NodeEnvelope.create(type, properties.getNodeId(), requestId, payload);
    }

    // Only Worker inference is an active request: REQUEST and STREAM_REQUEST carry a WorkerRequest
    // for a Worker, while a Router's handler (RoutingRequest) must leave the count untouched.
    private static ActiveRequestCounter inferenceCounter(ActiveRequestCounter counter, Class<?> requestType) {
        return counter != null && WorkerRequest.class.isAssignableFrom(requestType)
                ? counter
                : new ActiveRequestCounter();
    }

    private void cancelStreams(String reason) {
        if (streams != null) {
            streams.cancelAll(reason);
        }
    }

    private void cancelRequests(WebSocket webSocket, String reason) {
        if (requests != null) {
            requests.cancelAll(webSocket, reason);
        }
    }

    /** Package-private test seam: non-streaming REQUESTs not yet ended. */
    int activeRequestEntries() {
        return requests == null ? 0 : requests.size();
    }

    private static ThreadFactory daemonThreads(String namePrefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            String name = namePrefix.endsWith("-") ? namePrefix + counter.getAndIncrement() : namePrefix;
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    // ------------------------------------------------------------------
    // WebSocket.Listener
    // ------------------------------------------------------------------

    private final class ConnectionListener implements WebSocket.Listener {

        // java.net.http.WebSocket may deliver one text message across several onText calls
        // (last=false until the final fragment); accumulate here rather than acting on each
        // fragment - a REQUEST payload (a full prompt) can easily span more than one frame.
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            if (shuttingDown.get()) {
                // A handshake that was in flight when disconnect()/stop() ran just
                // succeeded; honor the shutdown instead of resurrecting the connection.
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
                return;
            }

            lastInboundNanos = System.nanoTime();
            WebSocketOutboundNodeConnection.this.webSocket = webSocket;
            backoff.reset();
            state.set(NodeConnectionState.CONNECTED);
            log.info("Connected to InfraMesh Console, nodeId={}", properties.getNodeId());
            startHeartbeat();
            startHealthReporting();
            if (shuttingDown.get()) {
                // disconnect() ran between the check above and here and found no connection to close
                disconnect();
                return;
            }
            webSocket.request(1);
            reportEndedRequests(webSocket);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            lastInboundNanos = System.nanoTime();
            buffer.append(data);
            webSocket.request(1);

            if (last) {
                String json = buffer.toString();
                buffer.setLength(0);
                handleMessage(webSocket, json);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            lastInboundNanos = System.nanoTime();
            webSocket.request(1);
            return null;
        }

        // java.net.http.WebSocket answers a Ping with a Pong by itself; a Ping also proves Console is alive.
        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            lastInboundNanos = System.nanoTime();
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            log.info("WebSocket closed by InfraMesh Console, statusCode={}, reason={}", statusCode, reason);
            handleDisconnected(webSocket, ReconnectPolicy.fromClose(statusCode));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.warn("WebSocket error on outbound connection to InfraMesh Console: {}", error.toString());
            handleDisconnected(webSocket);
        }
    }

    // ------------------------------------------------------------------
    // Inbound dispatch
    // ------------------------------------------------------------------

    // Never runs a handler on this (listener) thread - every handler call goes through
    // messageExecutor so heartbeats and connection events are never delayed by business code.
    private void handleMessage(WebSocket webSocket, String json) {
        NodeEnvelope<JsonNode> envelope;
        try {
            envelope = jsonMapper.readValue(json, ENVELOPE_TYPE);
        } catch (RuntimeException e) {
            log.debug("Failed to parse message from InfraMesh Console", e);
            return;
        }

        log.debug("Received message from InfraMesh Console, type={}", envelope.type());

        if (shuttingDown.get() && (envelope.type() == NodeMessageType.REQUEST || envelope.type() == NodeMessageType.STREAM_REQUEST)) {
            sendIfSameConnection(webSocket, newEnvelope(NodeMessageType.ERROR, envelope.requestId(),
                    new NodeError(NodeError.REQUEST_FAILED, "Node is shutting down")));
        } else if (envelope.type() == NodeMessageType.REQUEST) {
            handleRequest(webSocket, envelope);
        } else if (streams != null && envelope.type() == NodeMessageType.STREAM_REQUEST) {
            streams.start(webSocket, envelope);
        } else {
            if (streams != null && envelope.type() == NodeMessageType.CANCEL) {
                messageExecutor.execute(() -> streams.cancel(envelope.requestId(), "CANCEL received"));
            }
            // CANCEL names a requestId, not its kind: it may target a non-streaming REQUEST as well.
            if (requests != null && envelope.type() == NodeMessageType.CANCEL) {
                try {
                    messageExecutor.execute(() -> requests.cancel(webSocket, envelope.requestId()));
                } catch (RejectedExecutionException e) {
                    // Shutting down: stop() has already cancelled every request (disconnect) and interrupts
                    // the rest (shutdownNow) - nothing left for this CANCEL to do.
                    log.debug("Ignoring CANCEL during shutdown, requestId={}", envelope.requestId());
                }
            }
            if (envelope.type() == NodeMessageType.REQUEST_ENDED_ACK) {
                handleEndsAcknowledged(envelope.payload());
            }
            if (envelope.type() == NodeMessageType.REQUEST_STATUS) {
                handleStatusQuery(webSocket, envelope);
            }
            if (envelope.type() == NodeMessageType.ERROR && envelope.requestId() == null) {
                // An ERROR not tied to a request: the Console rejected something this node sent on its own - today a HEALTH
                // (wire-protocol.md §4.9). Logged for the operator, once per rejected message (HEALTH repeats every health-interval).
                JsonNode payload = envelope.payload();
                log.warn("InfraMesh Console rejected a message from this node (usually HEALTH): code={}, message={}",
                        printable(payload == null ? null : payload.path("code").asString(null)),
                        printable(payload == null ? null : payload.path("message").asString(null)));
            }
            dispatchToMessageHandlers(envelope);
        }
    }

    // Console-supplied text for a log line: control characters (including line breaks) replaced, length capped.
    private static String printable(String text) {
        if (text == null) {
            return null;
        }
        String flat = text.replaceAll("\\p{Cntrl}", " ");
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "...";
    }

    private void handleRequest(WebSocket webSocket, NodeEnvelope<JsonNode> envelope) {
        String requestId = envelope.requestId();

        if (requestHandler == null) {
            log.warn("Received REQUEST but no NodeRequestHandler is configured, rejecting. requestId={}", requestId);
            sendIfSameConnection(webSocket, newEnvelope(NodeMessageType.ERROR, requestId,
                    new NodeError(NodeError.UNSUPPORTED_REQUEST, "Node does not have an outbound request handler configured")));
            return;
        }

        requests.start(webSocket, envelope);
    }

    private void dispatchToMessageHandlers(NodeEnvelope<JsonNode> envelope) {
        for (NodeMessageHandler handler : messageHandlers) {
            messageExecutor.execute(() -> {
                try {
                    handler.handle(envelope);
                } catch (RuntimeException e) {
                    log.warn("NodeMessageHandler failed, type={}, messageId={}", envelope.type(), envelope.messageId(), e);
                }
            });
        }
    }

    // If the connection was replaced (disconnect -> reconnect) while a REQUEST was being served,
    // the stale RESPONSE/ERROR is dropped rather than sent over the new connection - Console has
    // already failed that request with the old connection, and it must not be mistaken for a
    // response on the new one. That an inference request has ended is still reported (requestEnded).
    void sendIfSameConnection(WebSocket originatingWebSocket, NodeEnvelope<?> envelope) {
        if (this.webSocket == originatingWebSocket) {
            send(envelope);
        } else {
            log.info("Dropping response for stale (replaced) connection, requestId={}", envelope.requestId());
        }
    }

    /** Sends an inference request's final message, if its connection is still the current one, and records its end. */
    void sendFinal(WebSocket originatingWebSocket, TrackedCall call, NodeEnvelope<?> finalMessage) {
        NodeRequestOutcome outcome = finalMessage.type() == NodeMessageType.RESPONSE ? NodeRequestOutcome.COMPLETED
                : finalMessage.payload() instanceof NodeError error && NodeError.CANCELLED.equals(error.code()) ? NodeRequestOutcome.CANCELLED
                : NodeRequestOutcome.FAILED;
        // Cancelled by this node's own shutdown: the client is to see a lost connection, not an answer - only the end is reported.
        if (outcome != NodeRequestOutcome.CANCELLED || !shuttingDown.get()) {
            sendIfSameConnection(originatingWebSocket, finalMessage);
        }
        requestEnded(originatingWebSocket, finalMessage.requestId(), call, outcome, false);
    }

    /** Tells Console that the end of this stream comes later than its cancel: before declared work starts, or if a cancel finds the handler call running. */
    void markStream(WebSocket originatingWebSocket, String requestId) {
        if (this.webSocket == originatingWebSocket && takesMarks(originatingWebSocket)) {
            send(newEnvelope(NodeMessageType.HEARTBEAT, requestId, new NodeHeartbeat()));
        }
    }

    /**
     * An inference request from {@code originatingWebSocket} is over: its handler call has returned, never started, or its
     * stream was cancelled, and none of the work it described with {@code WorkerCalls} runs any more - not merely asked to stop. If that
     * connection is already gone, the end is reported on the current one now, or on the next one.
     *
     * @param awaited a cancelled stream: Console waits to be told, even on the same connection
     */
    void requestEnded(WebSocket originatingWebSocket, String requestId, TrackedCall call, NodeRequestOutcome outcome, boolean awaited) {
        try {
            recordEnd(originatingWebSocket, requestId, outcome, awaited);
        } finally {
            unended.remove(String.valueOf(requestId), call);     // after recordEnd: a status asked in between is never UNKNOWN
        }
    }

    /** An inference request was taken; {@link #requestEnded} is called for it exactly once. */
    void requestStarted(String requestId, TrackedCall call) {
        unended.put(String.valueOf(requestId), call);
    }

    // Off the listener thread like every other send. Console asks only while it holds slots of requests whose client is gone, one message at a time.
    private void handleStatusQuery(WebSocket webSocket, NodeEnvelope<JsonNode> envelope) {
        NodeRequestStatusQuery query;
        try {
            query = jsonMapper.treeToValue(envelope.payload(), NodeRequestStatusQuery.class);
        } catch (RuntimeException e) {
            log.debug("Ignoring an unreadable REQUEST_STATUS", e);
            return;
        }
        if (query == null || query.requestIds() == null) {
            return;
        }
        try {
            messageExecutor.execute(() -> sendIfSameConnection(webSocket, newEnvelope(NodeMessageType.REQUEST_STATUS_REPORT, null,
                    new NodeRequestStatusReport(envelope.messageId(), query.requestIds().stream().filter(Objects::nonNull)
                            .limit(NodeRequestStatusQuery.MAX_REQUESTS).map(this::statusOf).toList()))));
        } catch (RejectedExecutionException e) {
            log.debug("Not answering REQUEST_STATUS, shutting down");
        }
    }

    private RequestStatus statusOf(String requestId) {
        TrackedCall call = unended.get(requestId);
        if (call != null) {
            return new RequestStatus(requestId, Status.RUNNING, call.declared() ? true : null);
        }
        return new RequestStatus(requestId, endedRequests.contains(requestId) ? Status.FINISHED : Status.UNKNOWN, null);
    }

    private boolean servesInference() {
        return requestHandler != null && WorkerRequest.class.isAssignableFrom(requestHandler.requestType()) || streams != null && streams.answersCancels();
    }

    // This connection answers REQUEST_STATUS - said here and not by configuration, so that a node never promises it for DIRECT or as a Router.
    private NodeHealthResponse withRequestStatus(NodeHealthResponse health) {
        if (health == null || !servesInference()) {
            return health;
        }
        String capability = NodeCapability.OUTBOUND_WORKER_REQUEST_STATUS.name();
        List<String> reported = health.capabilities() == null ? List.of() : health.capabilities();
        if (reported.contains(capability)) {
            return health;
        }
        return new NodeHealthResponse(health.status(), health.system(), health.runtime(),
                Stream.concat(reported.stream(), Stream.of(capability)).toList(), health.capabilityRevision());
    }

    private void recordEnd(WebSocket originatingWebSocket, String requestId, NodeRequestOutcome outcome, boolean awaited) {
        if (requestId == null) {
            return;
        }
        // Recorded before the check below, so a reconnect in between either finds it (onOpen) or is seen here.
        endedRequests.add(requestId, outcome, originatingWebSocket, System.nanoTime());
        WebSocket current = this.webSocket;
        if (current != null && (current != originatingWebSocket || awaited && takesMarks(current) || shuttingDown.get())) {
            reportEnded(current, List.of(new NodeRequestsEnded.Ended(requestId, outcome)));
        }
    }

    // Off the listener thread, through the same send path as everything else.
    private void reportEndedRequests(WebSocket current) {
        List<NodeRequestsEnded.Ended> ended = endedRequests.toReport(current, System.nanoTime());
        if (ended.isEmpty()) {
            return;
        }
        if (!understandsEnds(current)) {
            log.info("{} request(s) of earlier connections have ended, but this InfraMesh Console does not take reports - their capacity recovers when "
                    + "Console's lease expires", ended.size());
            return;
        }
        log.info("Reporting {} request(s) of earlier connections as ended", ended.size());
        try {
            messageExecutor.execute(() -> reportEnded(current, ended));
        } catch (RejectedExecutionException e) {
            log.debug("Not reporting ended requests, shutting down");
        }
    }

    private void reportEnded(WebSocket current, List<NodeRequestsEnded.Ended> ended) {
        if (!understandsEnds(current)) {
            return; // kept: the next Console may
        }
        for (int from = 0; from < ended.size(); from += NodeRequestsEnded.MAX_REQUESTS) {
            if (this.webSocket != current) {
                return; // lost again - the next connection reports them
            }
            send(newEnvelope(NodeMessageType.REQUEST_ENDED, null,
                    new NodeRequestsEnded(ended.subList(from, Math.min(from + NodeRequestsEnded.MAX_REQUESTS, ended.size())))));
        }
    }

    // An older Console selects no subprotocol, and would log every message of a type it does not know.
    private static boolean understandsEnds(WebSocket webSocket) {
        return NodeRequestsEnded.SUBPROTOCOL.equals(webSocket.getSubprotocol()) || takesMarks(webSocket);
    }

    private static boolean takesMarks(WebSocket webSocket) {
        return NodeRequestsEnded.SUBPROTOCOL_V2.equals(webSocket.getSubprotocol());
    }

    private void handleEndsAcknowledged(JsonNode payload) {
        try {
            NodeRequestsEndedAck ack = payload == null ? null : jsonMapper.treeToValue(payload, NodeRequestsEndedAck.class);
            if (ack != null && ack.requestIds() != null) {
                endedRequests.acknowledged(ack.requestIds());
            }
        } catch (RuntimeException e) {
            log.debug("Ignoring an unreadable REQUEST_ENDED_ACK", e); // they are reported again after the next reconnect
        }
    }

    /** Package-private test seam: ended requests still remembered. */
    int endedRequestEntries() {
        return endedRequests.size();
    }
}
