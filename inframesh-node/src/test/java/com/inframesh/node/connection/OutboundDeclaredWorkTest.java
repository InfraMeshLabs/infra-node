package com.inframesh.node.connection;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.connection.NodeRequestsEnded;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeConnectionMode;
import com.inframesh.node.enums.NodeMessageType;
import com.inframesh.node.monitor.ActiveRequestCounter;

import com.inframesh.node.worker.WorkerCalls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OUTBOUND requests whose handler describes its work with {@link WorkerCalls}: Console learns of their end when that work has ended, not
 * when it was asked to stop (wire-protocol.md §4.5.2) - against a real socket ({@link FakeConsoleServer}).
 */
class OutboundDeclaredWorkTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    private final UUID nodeId = UUID.randomUUID();
    private final ActiveRequestCounter active = new ActiveRequestCounter();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private FakeConsoleServer server;
    private WebSocketOutboundNodeConnection connection;

    @BeforeEach
    void startServer() throws Exception {
        server = new FakeConsoleServer();
    }

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        if (connection != null) {
            connection.stop();
        }
        server.close();
    }

    /** Runtime work that goes on after a cancel. */
    private String ignoresTheCancel() {
        started.countDown();
        while (true) {
            try {
                release.await();
                return "late";
            } catch (InterruptedException e) {
                // keep working
            }
        }
    }

    @Test
    void cancelledStream_endsWhenItsBlockingWorkHasReturned() throws Exception {
        connect(null, request -> Flux.just("first").concatWith(WorkerCalls.blocking(this::ignoresTheCancel)));
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(next()).isEqualTo("STREAM_CHUNK s1");      // the work is subscribed only after the first chunk ...
        assertThat(next()).isEqualTo("HEARTBEAT s1");         // ... and marked before it runs
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        send(NodeMessageType.CANCEL, "s1");
        assertNothingFor(300);
        assertThat(active.get()).as("still counted").isEqualTo(1);

        release.countDown();
        assertThat(next()).isEqualTo("REQUEST_ENDED s1 CANCELLED");
        awaitTrue(() -> active.get() == 0);
        assertNothingFor(200);
    }

    @Test
    void cancelledStreamDeclaredToEndWithTheCancel_isReportedAtOnce() throws Exception {
        connect(null, request -> WorkerCalls.endsOnCancel(Flux.never()));
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(next()).isEqualTo("HEARTBEAT s1");
        send(NodeMessageType.CANCEL, "s1");
        assertThat(next()).isEqualTo("REQUEST_ENDED s1 CANCELLED");
        assertThat(active.get()).isZero();
    }

    /** Every cancelled stream gets an answer, so that Console need not guess whether a mark is still on its way: here the end, at once. */
    @Test
    void undeclaredStream_isNotMarked_andItsCancelIsAnsweredAtOnce() throws Exception {
        connect(null, request -> Mono.fromCallable(this::ignoresTheCancel).subscribeOn(Schedulers.boundedElastic()).flux());
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        send(NodeMessageType.CANCEL, "s1");
        assertThat(next()).isEqualTo("REQUEST_ENDED s1 CANCELLED");
        awaitTrue(() -> active.get() == 0);
        assertNothingFor(300);
    }

    /** The cancel overtakes the declaration: the mark answers it, the declared work never starts, and the end follows. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelWhileTheHandlerIsStillBuildingItsStream_isAnsweredByAMark(boolean declares) throws Exception {
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        connect(null, request -> {
            ignoresTheCancel();
            Mono<String> work = Mono.fromCallable(() -> "run " + runs.incrementAndGet());
            return (declares ? WorkerCalls.blocking(() -> "run " + runs.incrementAndGet()) : work).flux();
        });
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        send(NodeMessageType.CANCEL, "s1");
        assertThat(next()).isEqualTo("HEARTBEAT s1");
        assertNothingFor(300);
        release.countDown();
        String answer = next();
        if (answer.equals("HEARTBEAT s1")) {
            answer = next();        // the declaration itself, right behind
        }
        assertThat(answer).isEqualTo("REQUEST_ENDED s1 CANCELLED");
        assertNothingFor(200);
        assertThat(runs).hasValue(0);
    }

    /** CANCEL right behind its STREAM_REQUEST, many times: whatever it meets, there is exactly one end, and never a mark after it that Console would wait on. */
    @Test
    void cancelRightBehindTheRequest_alwaysEndsOnce() throws Exception {
        connect(null, request -> WorkerCalls.endsOnCancel(Flux.never()));
        for (int i = 0; i < 300; i++) {
            send(NodeMessageType.STREAM_REQUEST, "s" + i);
            send(NodeMessageType.CANCEL, "s" + i);
        }
        java.util.Set<String> ended = new java.util.HashSet<>();
        while (ended.size() < 300) {
            String message = next();
            if (message.startsWith("REQUEST_ENDED")) {
                assertThat(ended.add(message)).isTrue();
            }
        }
        awaitTrue(() -> active.get() == 0);
    }

    @Test
    void completedDeclaredStream_endsWithItsOwnMessageOnly() throws Exception {
        connect(null, request -> WorkerCalls.endsOnCancel(Flux.just("a")));
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(List.of(next(), next(), next())).containsExactly("HEARTBEAT s1", "STREAM_CHUNK s1", "STREAM_COMPLETE s1");
        send(NodeMessageType.CANCEL, "s1"); // crossed with the end
        assertNothingFor(300);
    }

    /** Neither a Console that knows only reports after a reconnect nor one that knows none gets a mark or a report it does not expect. */
    @ParameterizedTest
    @ValueSource(strings = {NodeRequestsEnded.SUBPROTOCOL, ""})
    void consoleWithoutMarks_seesNothingNew(String selected) throws Exception {
        server.subprotocol = selected;
        server.olderConsole = selected.isEmpty();
        connect(null, request -> WorkerCalls.endsOnCancel(Flux.<String>never()).startWith("first"));
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(next()).isEqualTo("STREAM_CHUNK s1");
        send(NodeMessageType.CANCEL, "s1");
        awaitTrue(() -> active.get() == 0);
        assertNothingFor(300);
    }

    /** Lost connection, for both forms: the next Console is told when the work has ended, not that it was cancelled. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lostConnection_isReportedWhenTheWorkHasReturned(boolean stream) throws Exception {
        connect(request -> WorkerCalls.blocking(this::ignoresTheCancel).block(), request -> WorkerCalls.blocking(this::ignoresTheCancel).flux());
        send(stream ? NodeMessageType.STREAM_REQUEST : NodeMessageType.REQUEST, "r1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        if (stream) {
            assertThat(next()).isEqualTo("HEARTBEAT r1");
        }
        server.dropCurrentConnection();
        assertThat(server.awaitHandshakeHeaders(5)).isNotNull();
        awaitTrue(connection::isConnected);
        assertNothingFor(300);
        release.countDown();
        assertThat(next()).isEqualTo("REQUEST_ENDED r1 CANCELLED");
    }

    @Test
    void cancelledInvoke_answersWhenItsBlockingWorkHasReturned() throws Exception {
        connect(request -> WorkerCalls.blocking(this::ignoresTheCancel).block(), null);
        send(NodeMessageType.REQUEST, "r1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        send(NodeMessageType.CANCEL, "r1");
        assertNothingFor(300);     // block() has returned long ago
        assertThat(active.get()).isEqualTo(1);
        release.countDown();
        assertThat(next()).isEqualTo("ERROR r1 CANCELLED");
        assertThat(active.get()).isZero();
        assertNothingFor(200);
    }

    /** The client still waits for this answer: work left behind must not hold it back. */
    @Test
    void handlerThatGivesUpByItself_answersAtOnce() throws Exception {
        connect(request -> WorkerCalls.blocking(this::ignoresTheCancel).block(Duration.ofMillis(200)), null);
        send(NodeMessageType.REQUEST, "r1");
        assertThat(next()).startsWith("ERROR r1");
        assertThat(release.getCount()).as("the work still runs").isEqualTo(1);
    }

    /** One publisher built once and used for every request: each subscription belongs to its own request. */
    @Test
    void sharedPublisherInstance_belongsToTheRequestThatSubscribes() throws Exception {
        Flux<String> built = WorkerCalls.endsOnCancel(Flux.never());
        connect(null, request -> built);
        for (String id : List.of("s1", "s2")) {
            send(NodeMessageType.STREAM_REQUEST, id);
            assertThat(next()).isEqualTo("HEARTBEAT " + id);
        }
        send(NodeMessageType.CANCEL, "s2");
        assertThat(next()).isEqualTo("REQUEST_ENDED s2 CANCELLED");
        assertThat(active.get()).isEqualTo(1);
    }

    @Test
    void shutdown_reportsWhatEndedWithTheCancelBeforeItCloses() throws Exception {
        connect(null, request -> WorkerCalls.endsOnCancel(Flux.never()));
        send(NodeMessageType.STREAM_REQUEST, "s1");
        assertThat(next()).isEqualTo("HEARTBEAT s1");
        connection.stop();
        assertThat(next()).isEqualTo("REQUEST_ENDED s1 CANCELLED");
    }

    /** The last messages of a node that stops: without them Console holds the slots for its whole grace period. */
    @Test
    void shutdown_reportsAnInvokeThatStopsWithIt_andDoesNotWaitForOneThatDoesNot() throws Exception {
        connect(request -> {
            if (request.messages().get(0).content().equals("deaf")) {
                return ignoresTheCancel();
            }
            started.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "stopped";
        }, null);
        send(NodeMessageType.REQUEST, "r1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST, nodeId, "r2",
                new WorkerRequest(List.of(ChatMessage.user("deaf")), null))));
        awaitTrue(() -> active.get() == 2);
        long before = System.nanoTime();
        connection.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - before)).isBetween(Duration.ofMillis(900), Duration.ofSeconds(3));
        // Not ERROR: the client of r1 sees the connection close, as before.
        assertThat(next()).isEqualTo("REQUEST_ENDED r1 CANCELLED");
        assertNothingFor(100);
    }

    /** v2 promises an answer to every cancelled stream (Console holds the slot until it comes) - a node where nobody would give it does not offer it. */
    @ParameterizedTest
    @ValueSource(strings = {"none", "other type", "WorkerRequest"})
    void v2IsOfferedOnlyByANodeThatAnswersCancels(String streamHandler) throws Exception {
        server.subprotocol = NodeRequestsEnded.SUBPROTOCOL;
        connection = new WebSocketOutboundNodeConnection(properties(), null, switch (streamHandler) {
            case "none" -> null;
            case "other type" -> NodeStreamRequestHandler.of(JsonNode.class, request -> Flux.never());
            default -> NodeStreamRequestHandler.of(WorkerRequest.class, request -> Flux.never());
        }, List.of(), null, active);
        connection.start();
        String offered = server.awaitHandshakeHeaders(5).entrySet().stream().filter(header -> header.getKey().equalsIgnoreCase("Sec-WebSocket-Protocol"))
                .findFirst().orElseThrow().getValue();
        assertThat(offered.split(", ?")).contains(NodeRequestsEnded.SUBPROTOCOL);
        assertThat(offered.contains(NodeRequestsEnded.SUBPROTOCOL_V2)).isEqualTo(streamHandler.equals("WorkerRequest"));
    }

    /**
     * Send path really full: Console stops reading while streams flood it, so the TCP buffers fill and every sender waits behind the one that is
     * blocked - marks, ends and heartbeats too. The connection is given up after response-timeout, and the next one hears of every end exactly
     * once: the undeclared streams at once, the declared work when it has returned.
     */
    @Test
    void fullSendPath_losesNoEnd() throws Exception {
        String chunk = "x".repeat(64 * 1024);
        responseTimeout = Duration.ofSeconds(1);
        connect(null, request -> request.messages().get(0).content().equals("declared")
                ? Flux.just("first").concatWith(WorkerCalls.blocking(this::ignoresTheCancel))
                : Flux.<String>generate(sink -> sink.next(chunk)).subscribeOn(Schedulers.boundedElastic()));
        send(NodeMessageType.STREAM_REQUEST, "declared", "declared");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        server.stopReading();
        int floods = 8;
        for (int i = 0; i < floods; i++) {
            send(NodeMessageType.STREAM_REQUEST, "f" + i);
        }
        Thread.sleep(300);                                      // the buffers are full now
        send(NodeMessageType.CANCEL, "declared");
        for (int i = 0; i < floods / 2; i++) {
            send(NodeMessageType.CANCEL, "f" + i);              // answered behind the blocked chunks - or by the next connection
        }
        assertThat(server.awaitHandshakeHeaders(10)).as("given up and connected again").isNotNull();
        server.clearTextFrames();
        server.resumeReading();

        java.util.List<String> ended = new java.util.ArrayList<>();
        java.util.function.IntConsumer awaitEnds = count -> {
            while (ended.size() < count) {
                try {
                    String text = server.awaitTextFrame(5);
                    assertThat(text).as("ends so far: " + ended).isNotNull();
                    if (!text.contains("REQUEST_ENDED")) {
                        continue;                               // rest of the flood (fragments) in the old connection's buffers
                    }
                    JSON.readTree(text).at("/payload/requests").forEach(end -> ended.add(end.get("requestId").asString()));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        awaitEnds.accept(floods);
        assertThat(ended).doesNotContain("declared").doesNotHaveDuplicates();
        awaitTrue(() -> active.get() == 1);
        release.countDown();
        awaitEnds.accept(floods + 1);
        assertThat(ended).contains("declared").doesNotHaveDuplicates();
        awaitTrue(() -> active.get() == 0);
    }

    /** REQUEST_STATUS (wire-protocol.md §4.5.3): running is said only while the handler or its declared work really runs - a cancel changes nothing. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void status_followsTheDeclaredWork_throughCancelAndReconnect(boolean stream) throws Exception {
        connect(request -> WorkerCalls.blocking(this::ignoresTheCancel).block(), request -> WorkerCalls.blocking(this::ignoresTheCancel).flux());
        send(stream ? NodeMessageType.STREAM_REQUEST : NodeMessageType.REQUEST, "r1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        if (stream) {
            assertThat(next()).isEqualTo("HEARTBEAT r1");
        }
        assertThat(status("r1", "never seen")).containsExactly("r1 RUNNING true", "never seen UNKNOWN null");

        send(NodeMessageType.CANCEL, "r1");
        assertThat(status("r1")).as("cancelled, still running").containsExactly("r1 RUNNING true");
        server.dropCurrentConnection();
        assertThat(server.awaitHandshakeHeaders(5)).isNotNull();
        awaitTrue(connection::isConnected);
        assertThat(status("r1")).as("asked by the next Console").containsExactly("r1 RUNNING true");

        release.countDown();
        assertThat(next()).isEqualTo("REQUEST_ENDED r1 CANCELLED");
        assertThat(status("r1")).containsExactly("r1 FINISHED null");
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST_ENDED_ACK, nodeId, null,
                new com.inframesh.node.dto.connection.NodeRequestsEndedAck(List.of("r1")))));
        awaitTrue(() -> connection.endedRequestEntries() == 0);
        assertThat(status("r1")).as("forgotten once acknowledged").containsExactly("r1 UNKNOWN null");
    }

    /** The handler runs, but nothing says that its end will be known - Console must not read this as a declared run. */
    @Test
    void status_ofAnUndeclaredHandler_isNotDeclared() throws Exception {
        connect(request -> ignoresTheCancel(), null);
        send(NodeMessageType.REQUEST, "r1");
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(status("r1")).containsExactly("r1 RUNNING null");
        release.countDown();
        assertThat(next()).startsWith("RESPONSE r1");
        awaitTrue(() -> connection.endedRequestEntries() == 1);
        assertThat(status("r1")).containsExactly("r1 FINISHED null");
    }

    @Test
    void unreadableStatusQuery_isIgnored() throws Exception {
        connect(request -> "ok", null);
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST_STATUS, nodeId, null, "text")));
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(NodeMessageType.REQUEST_STATUS, nodeId, null, null)));
        assertNothingFor(200);
        List<String> many = java.util.stream.IntStream.range(0, 1_000).mapToObj(i -> "id" + i).toList();
        assertThat(status(many.toArray(String[]::new))).hasSize(com.inframesh.node.dto.connection.NodeRequestStatusQuery.MAX_REQUESTS);
    }

    // ------------------------------------------------------------------ helpers

    /** Asks, and returns "requestId status declared" of each answer. */
    private List<String> status(String... requestIds) throws Exception {
        NodeEnvelope<?> query = NodeEnvelope.create(NodeMessageType.REQUEST_STATUS, nodeId, null,
                new com.inframesh.node.dto.connection.NodeRequestStatusQuery(List.of(requestIds)));
        server.sendTextFrame(JSON.writeValueAsString(query));
        JsonNode frame = JSON.readTree(server.awaitTextFrame(5));
        assertThat(frame.get("type").asString()).isEqualTo("REQUEST_STATUS_REPORT");
        assertThat(frame.at("/payload/queryId").asString()).isEqualTo(query.messageId());
        return frame.at("/payload/requests").valueStream()
                .map(answer -> answer.get("requestId").asString() + " " + answer.get("status").asString() + " " + (answer.has("declared") ? answer.get("declared").asString() : null))
                .toList();
    }

    private Duration responseTimeout;

    private interface Handler<T> {
        T handle(WorkerRequest request);
    }

    private NodeConnectionProperties properties() {
        NodeConnectionProperties properties = new NodeConnectionProperties();
        properties.setConnectionMode(NodeConnectionMode.OUTBOUND);
        properties.setConsoleUrl(server.baseUrl());
        properties.setNodeId(nodeId);
        properties.setCredential("credential");
        properties.getOutbound().setHeartbeatInterval(Duration.ofSeconds(30));
        properties.getOutbound().getReconnect().setInitialDelay(Duration.ofMillis(50));
        properties.getOutbound().getReconnect().setMaxDelay(Duration.ofMillis(100));
        if (responseTimeout != null) {
            properties.getOutbound().setResponseTimeout(responseTimeout);
        }
        return properties;
    }

    private void connect(Handler<String> invoke, Handler<Flux<String>> stream) throws Exception {
        connection = new WebSocketOutboundNodeConnection(properties(),
                invoke == null ? null : NodeRequestHandler.of(WorkerRequest.class, invoke::handle),
                stream == null ? null : NodeStreamRequestHandler.of(WorkerRequest.class, stream::handle), List.of(), null, active);
        connection.start();
        assertThat(server.awaitHandshakeHeaders(5)).isNotNull();
        awaitTrue(connection::isConnected);
    }

    private void send(NodeMessageType type, String requestId) throws Exception {
        send(type, requestId, "hi");
    }

    private void send(NodeMessageType type, String requestId, String content) throws Exception {
        server.sendTextFrame(JSON.writeValueAsString(NodeEnvelope.create(type, nodeId, requestId,
                type == NodeMessageType.CANCEL ? null : new WorkerRequest(List.of(ChatMessage.user(content)), null))));
    }

    /** "TYPE requestId [outcome | code]" of the next message. */
    private String next() throws InterruptedException {
        String text = server.awaitTextFrame(5);
        assertThat(text).as("a message").isNotNull();
        JsonNode frame = JSON.readTree(text);
        JsonNode ended = frame.at("/payload/requests/0");
        String type = frame.get("type").asString();
        return ended.isObject() ? type + " " + ended.get("requestId").asString() + " " + ended.get("outcome").asString()
                : type + " " + frame.get("requestId").asString() + (type.equals("ERROR") ? " " + frame.at("/payload/code").asString() : "");
    }

    private void assertNothingFor(long millis) throws InterruptedException {
        Thread.sleep(millis);
        assertThat(server.awaitTextFrame(0)).isNull();
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
            Thread.sleep(10);
        }
    }
}
