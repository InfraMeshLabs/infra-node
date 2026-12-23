package com.inframesh.node.connection;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeConnectionMode;
import com.inframesh.node.enums.NodeMessageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * After a connection loss the node reports, on the next connection, which inference requests of the lost one have ended
 * (wire-protocol.md §4.5) - against a real socket ({@link FakeConsoleServer}).
 */
class EndedRequestReportTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    private final UUID nodeId = UUID.randomUUID();
    private FakeConsoleServer server;
    private WebSocketOutboundNodeConnection connection;

    @BeforeEach
    void startServer() throws Exception {
        server = new FakeConsoleServer();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null) {
            connection.stop();
            connection.disconnect();
        }
        server.close();
    }

    @Test
    void endIsReportedAgainAfterEveryLoss_untilItExpires() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        connect(blockingUntilInterrupted(started), null, Duration.ofSeconds(30));
        request(NodeMessageType.REQUEST, "req-1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        for (int loss = 0; loss < 3; loss++) {
            reconnect();
            assertThat(awaitEnds(Set.of("req-1"))).as("loss " + loss).containsExactly("req-1");
        }
        assertThat(connection.endedRequestEntries()).isEqualTo(1);
    }

    @Test
    void responseSentJustBeforeTheLoss_isReported_unlessConsoleAnsweredAPingSentAfterIt() throws Exception {
        connect(NodeRequestHandler.of(WorkerRequest.class, request -> "done"), null, Duration.ofMillis(100));
        request(NodeMessageType.REQUEST, "confirmed");
        awaitTrue(() -> connection.endedRequestEntries() == 0 && server.pingsReceived() > 1);

        server.freeze(); // reads, but answers no Ping: the node cannot know what Console received
        request(NodeMessageType.REQUEST, "unconfirmed");
        awaitTrue(() -> connection.endedRequestEntries() == 1);
        server.clearTextFrames();
        reconnect();

        assertThat(awaitEnds(Set.of("unconfirmed"))).containsExactly("unconfirmed");
    }

    @Test
    void cancelledStreamIsReported() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        connect(null, NodeStreamRequestHandler.of(WorkerRequest.class, request -> Flux.never().doOnSubscribe(s -> subscribed.countDown())),
                Duration.ofSeconds(30));
        request(NodeMessageType.STREAM_REQUEST, "stream-1");
        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();

        reconnect();
        assertThat(awaitEnds(Set.of("stream-1"))).containsExactly("stream-1");
    }

    @Test
    void streamWhoseHandlerCallIsStillRunning_isNotReportedUntilItReturns() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        connect(null, NodeStreamRequestHandler.of(WorkerRequest.class, request -> {
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Flux.never();
        }), Duration.ofSeconds(30));
        request(NodeMessageType.STREAM_REQUEST, "stream-1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        reconnect();
        Thread.sleep(300);
        assertThat(connection.endedRequestEntries()).isZero();

        release.countDown();
        assertThat(awaitEnds(Set.of("stream-1"))).containsExactly("stream-1");
    }

    @Test
    void manyEnds_areAllReported_andDoNotHoldUpNewRequests() throws Exception {
        int requests = 200;
        CountDownLatch started = new CountDownLatch(requests);
        CountDownLatch lost = new CountDownLatch(1);
        connect(NodeRequestHandler.of(WorkerRequest.class, request -> {
            if (lost.getCount() == 0) {
                return "new";
            }
            started.countDown();
            waitUntilInterrupted();
            return "never";
        }), null, Duration.ofSeconds(30));
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < requests; i++) {
            expected.add("req-" + i);
            request(NodeMessageType.REQUEST, "req-" + i);
        }
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        lost.countDown();
        reconnect();
        request(NodeMessageType.REQUEST, "new");

        Set<String> ended = new HashSet<>();
        boolean answered = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((!answered || ended.size() < requests) && System.nanoTime() < deadline) {
            JsonNode frame = nextFinal();
            if (frame != null && frame.get("type").asString().equals("RESPONSE")) {
                assertThat(frame.get("requestId").asString()).isEqualTo("new");
                answered = true;
            } else if (frame != null) {
                ended.add(frame.get("requestId").asString());
            }
        }
        assertThat(answered).isTrue();
        assertThat(ended).isEqualTo(expected);
    }

    // ------------------------------------------------------------------ what is remembered

    @Test
    void remembersABoundedNumberOfIds_forABoundedTime() {
        EndedRequests ended = new EndedRequests();
        WebSocket lost = fakeWebSocket();
        for (int i = 0; i <= EndedRequests.MAX_ENTRIES; i++) {
            ended.add("r" + i, lost, i);
        }
        assertThat(ended.size()).isEqualTo(EndedRequests.MAX_ENTRIES);
        List<String> report = ended.toReport(fakeWebSocket(), EndedRequests.MAX_ENTRIES);
        assertThat(report).doesNotContain("r0").startsWith("r1").endsWith("r" + EndedRequests.MAX_ENTRIES);

        assertThat(ended.toReport(fakeWebSocket(), EndedRequests.RETENTION_NANOS + 10)).startsWith("r10");
        assertThat(ended.toReport(fakeWebSocket(), 2 * EndedRequests.RETENTION_NANOS)).isEmpty();
        assertThat(ended.size()).isZero();
    }

    @Test
    void aPongConfirmsOnlyEndsSentBeforeItsPing_onTheSameConnection() {
        EndedRequests ended = new EndedRequests();
        WebSocket first = fakeWebSocket();
        WebSocket second = fakeWebSocket();
        ended.add("before", first, 10);
        ended.add("after", first, 30);
        ended.delivered(second, 100);
        assertThat(ended.size()).isEqualTo(2);
        ended.delivered(first, 20);
        assertThat(ended.toReport(second, 40)).containsExactly("after");
        ended.delivered(first, 100); // a late Pong of the lost connection
        ended.delivered(second, 100);
        assertThat(ended.toReport(second, 40)).as("a reported end is kept for the next loss").containsExactly("after");
    }

    // ------------------------------------------------------------------ helpers

    private static void waitUntilInterrupted() {
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            throw new IllegalStateException("interrupted");
        }
    }

    private static NodeRequestHandler<WorkerRequest, String> blockingUntilInterrupted(CountDownLatch started) {
        return NodeRequestHandler.of(WorkerRequest.class, request -> {
            started.countDown();
            waitUntilInterrupted();
            return "never";
        });
    }

    private void connect(NodeRequestHandler<?, ?> handler, NodeStreamRequestHandler<?, ?> streamHandler, Duration heartbeat) throws Exception {
        NodeConnectionProperties properties = new NodeConnectionProperties();
        properties.setConnectionMode(NodeConnectionMode.OUTBOUND);
        properties.setConsoleUrl(server.baseUrl());
        properties.setNodeId(nodeId);
        properties.setCredential("credential");
        properties.getOutbound().setHeartbeatInterval(heartbeat);
        properties.getOutbound().getReconnect().setInitialDelay(Duration.ofMillis(50));
        properties.getOutbound().getReconnect().setMaxDelay(Duration.ofMillis(100));
        connection = new WebSocketOutboundNodeConnection(properties, handler, streamHandler, List.of(), null, null);
        connection.connect();
        assertThat(server.awaitHandshakeHeaders(5)).isNotNull();
        awaitTrue(connection::isConnected);
    }

    private void reconnect() throws Exception {
        server.dropCurrentConnection();
        assertThat(server.awaitHandshakeHeaders(5)).isNotNull();
        awaitTrue(connection::isConnected);
    }

    private void request(NodeMessageType type, String requestId) throws Exception {
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(type, nodeId, requestId, new WorkerRequest(List.of(ChatMessage.user("hi")), null))));
    }

    /** Every ERROR(CANCELLED) until all of {@code expected} arrived; any other final message fails the test. */
    private List<String> awaitEnds(Set<String> expected) throws InterruptedException {
        List<String> ends = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ends.containsAll(expected) && System.nanoTime() < deadline) {
            JsonNode frame = nextFinal();
            if (frame != null) {
                assertThat(frame.get("type").asString()).isEqualTo("ERROR");
                assertThat(frame.at("/payload/code").asString()).isEqualTo(NodeError.CANCELLED);
                ends.add(frame.get("requestId").asString());
            }
        }
        return ends;
    }

    private JsonNode nextFinal() throws InterruptedException {
        String frame = server.awaitTextFrame(1);
        if (frame == null) {
            return null;
        }
        JsonNode node = JSON.readTree(frame);
        return node.get("type").asString().equals("HEARTBEAT") ? null : node;
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static WebSocket fakeWebSocket() {
        return (WebSocket) Proxy.newProxyInstance(WebSocket.class.getClassLoader(), new Class<?>[]{WebSocket.class}, (proxy, method, args) -> switch (method.getName()) {
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> null;
        });
    }
}
