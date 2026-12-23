package com.inframesh.node.connection;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.connection.NodeRequestsEnded;
import com.inframesh.node.dto.connection.NodeRequestsEndedAck;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeConnectionMode;
import com.inframesh.node.enums.NodeMessageType;
import com.inframesh.node.enums.NodeRequestOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * (wire-protocol.md §4.5.1) - against a real socket ({@link FakeConsoleServer}).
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
    void endIsReportedAfterEveryLoss_untilConsoleAcknowledgesIt() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        connect(blockingUntilInterrupted(started), null, Duration.ofSeconds(30));
        request(NodeMessageType.REQUEST, "req-1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        for (int loss = 0; loss < 3; loss++) {
            reconnect();
            assertThat(awaitEnds(Set.of("req-1"))).as("loss " + loss).containsExactly("req-1 CANCELLED");
        }
        acknowledge("someone-else", "req-1");
        awaitTrue(() -> connection.endedRequestEntries() == 0);

        reconnect();
        assertThat(server.awaitTextFrame(1)).isNull();
    }

    @Test
    void finalMessageOfTheLostConnection_isReportedWithItsOutcome_evenIfConsoleReadIt() throws Exception {
        connect(NodeRequestHandler.of(WorkerRequest.class, request -> {
            if (request.messages().get(0).content().equals("fail")) {
                throw new IllegalStateException("handler failed");
            }
            return "secret result";
        }), null, Duration.ofMillis(100));
        request(NodeMessageType.REQUEST, "ok");
        request(NodeMessageType.REQUEST, "failed", "fail");
        awaitTrue(() -> connection.endedRequestEntries() == 2 && server.pingsReceived() > 2); // Pongs came back: read is not released
        assertThat(connection.endedRequestEntries()).isEqualTo(2);
        server.clearTextFrames();
        reconnect();

        assertThat(awaitEnds(Set.of("ok", "failed"))).containsExactlyInAnyOrder("ok COMPLETED", "failed FAILED");
    }

    @Test
    void olderConsole_getsNoReport_butTheNextConsoleDoes() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        connect(blockingUntilInterrupted(started), null, Duration.ofSeconds(30));
        request(NodeMessageType.REQUEST, "req-1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        server.olderConsole = true;
        reconnect();
        assertThat(server.awaitTextFrame(1)).isNull();

        server.olderConsole = false;
        reconnect();
        assertThat(awaitEnds(Set.of("req-1"))).containsExactly("req-1 CANCELLED");
    }

    @Test
    void errorThrownByAHandler_isAnEndToo() throws Exception {
        connect(NodeRequestHandler.of(WorkerRequest.class, request -> {
            throw new StackOverflowError("test");
        }), null, Duration.ofSeconds(30));
        request(NodeMessageType.REQUEST, "req-1");
        awaitTrue(() -> connection.endedRequestEntries() == 1);
        reconnect();
        assertThat(awaitEnds(Set.of("req-1"))).containsExactly("req-1 FAILED");
    }

    @Test
    void cancelledStreamIsReported() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        connect(null, NodeStreamRequestHandler.of(WorkerRequest.class, request -> Flux.never().doOnSubscribe(s -> subscribed.countDown())),
                Duration.ofSeconds(30));
        request(NodeMessageType.STREAM_REQUEST, "stream-1");
        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();

        reconnect();
        assertThat(awaitEnds(Set.of("stream-1"))).containsExactly("stream-1 CANCELLED");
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
        assertThat(awaitEnds(Set.of("stream-1"))).containsExactly("stream-1 CANCELLED");
    }

    @Test
    void manyEnds_areAllReported_andDoNotHoldUpNewRequests() throws Exception {
        int requests = 300; // more than one message holds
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
                assertThat(frame.at("/payload/requests").size()).isLessThanOrEqualTo(NodeRequestsEnded.MAX_REQUESTS);
                frame.at("/payload/requests").forEach(end -> ended.add(end.get("requestId").asString()));
            }
        }
        assertThat(answered).isTrue();
        assertThat(ended).isEqualTo(expected);
    }

    /** 256 per message at the border, never more than the 1,024 this node remembers, and only acknowledged ids are forgotten. */
    @ParameterizedTest
    @CsvSource({"256,1", "257,2", "1024,4", "1500,4"})
    void reportsOfManyEnds_areSplit_andAPartialAcknowledgementLeavesTheRest(int requests, int messages) throws Exception {
        connect(NodeRequestHandler.of(WorkerRequest.class, request -> "done"), null, Duration.ofSeconds(30));
        for (int i = 0; i < requests; i++) {
            request(NodeMessageType.REQUEST, "r" + i);
        }
        for (int i = 0; i < requests; i++) {
            assertThat(nextFinal()).isNotNull();
        }
        int remembered = Math.min(requests, EndedRequests.MAX_ENTRIES);
        awaitTrue(() -> connection.endedRequestEntries() == remembered);

        reconnect();
        List<String> reported = reportedIds(messages);
        assertThat(reported).hasSize(remembered).doesNotHaveDuplicates();

        acknowledge(reported.get(0));
        acknowledge(reported.get(0), "unknown");     // again, and one this node never had
        awaitTrue(() -> connection.endedRequestEntries() == remembered - 1);
        reconnect();
        assertThat(reportedIds((remembered - 1 + 255) / 256)).hasSize(remembered - 1).doesNotContain(reported.get(0));
    }

    private List<String> reportedIds(int messages) throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < messages; i++) {
            JsonNode requests = nextFinal().at("/payload/requests");
            assertThat(requests.size()).isBetween(1, NodeRequestsEnded.MAX_REQUESTS);
            requests.forEach(end -> ids.add(end.get("requestId").asString()));
        }
        assertThat(server.awaitTextFrame(0)).isNull();
        return ids;
    }

    // ------------------------------------------------------------------ what is remembered

    @Test
    void remembersABoundedNumberOfIds_forABoundedTime() {
        EndedRequests ended = new EndedRequests();
        WebSocket lost = fakeWebSocket();
        for (int i = 0; i <= EndedRequests.MAX_ENTRIES; i++) {
            ended.add("r" + i, NodeRequestOutcome.COMPLETED, lost, i);
        }
        assertThat(ended.size()).isEqualTo(EndedRequests.MAX_ENTRIES);
        assertThat(ids(ended, EndedRequests.MAX_ENTRIES)).doesNotContain("r0").startsWith("r1").endsWith("r" + EndedRequests.MAX_ENTRIES);

        assertThat(ids(ended, EndedRequests.RETENTION_NANOS + 10)).startsWith("r10");
        assertThat(ids(ended, 2 * EndedRequests.RETENTION_NANOS)).isEmpty();
        assertThat(ended.size()).isZero();
    }

    @Test
    void newCompletions_doNotPushOutEndsConsoleHasNotConfirmed() {
        EndedRequests ended = new EndedRequests();
        ended.add("unconfirmed", NodeRequestOutcome.CANCELLED, fakeWebSocket(), 0);
        WebSocket live = fakeWebSocket();
        assertThat(ended.toReport(live, 1)).hasSize(1);
        for (int i = 0; i < 2 * EndedRequests.MAX_ENTRIES; i++) {
            ended.add("live" + i, NodeRequestOutcome.COMPLETED, live, 2);
        }
        assertThat(ended.size()).isEqualTo(EndedRequests.MAX_ENTRIES);
        assertThat(ended.toReport(live, 3)).as("reported requests only").extracting(NodeRequestsEnded.Ended::requestId).containsExactly("unconfirmed");
    }

    private static List<String> ids(EndedRequests ended, long now) {
        return ended.toReport(fakeWebSocket(), now).stream().map(NodeRequestsEnded.Ended::requestId).toList();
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
        request(type, requestId, "hi");
    }

    private void request(NodeMessageType type, String requestId, String content) throws Exception {
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(type, nodeId, requestId, new WorkerRequest(List.of(ChatMessage.user(content)), null))));
    }

    private void acknowledge(String... requestIds) throws Exception {
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST_ENDED_ACK, nodeId, null, new NodeRequestsEndedAck(List.of(requestIds)))));
    }

    /** "id outcome" of every reported end until all of {@code expected} arrived; any other message fails the test. */
    private List<String> awaitEnds(Set<String> expected) throws InterruptedException {
        List<String> ends = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!seen.containsAll(expected) && System.nanoTime() < deadline) {
            JsonNode frame = nextFinal();
            if (frame != null) {
                assertThat(frame.get("type").asString()).isEqualTo("REQUEST_ENDED");
                assertThat(frame.toString()).doesNotContain("secret");
                for (JsonNode end : frame.at("/payload/requests")) {
                    seen.add(end.get("requestId").asString());
                    ends.add(end.get("requestId").asString() + " " + end.get("outcome").asString());
                }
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
