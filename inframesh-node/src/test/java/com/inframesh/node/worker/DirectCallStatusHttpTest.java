package com.inframesh.node.worker;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.filter.NodeApiKeyPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** DIRECT_WORKER_CALL_STATUS over real HTTP on both stacks: what a call's status says while its handler runs, ends, or loses its caller. */
@ExtendWith(OutputCaptureExtension.class)
class DirectCallStatusHttpTest {

    static final String KEY = "1b4e28ba-2fa1-11d2-883f-0016d3cca427";
    static final String TOKEN = "Tk_-" + "a".repeat(39);

    static volatile CountDownLatch started;
    static volatile CountDownLatch release;

    // Ignores interrupts, like a runtime client that does not honour them.
    static String deafWork() {
        started.countDown();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            try {
                if (release.await(100, TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException e) {
                // keep working
            }
        }
        return "done";
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(ServletWorker.class)
    static class ServletNode {
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(ReactiveWorker.class)
    static class ReactiveNode {
    }

    @RestController
    static class ServletWorker {
        @PostMapping(NodeEndpoints.INVOKE)
        String invoke(@RequestBody String body) {
            return switch (body) {
                case "block" -> deafWork();
                case "fail" -> throw new IllegalStateException("handler failed");
                default -> "ok";
            };
        }

        @PostMapping(NodeEndpoints.INVOKE_V2)
        DeferredResult<String> async(@RequestBody String body) {
            DeferredResult<String> result = new DeferredResult<>(body.equals("timeout") ? 300L : 20_000L);
            if (!body.equals("timeout")) {
                CompletableFuture.supplyAsync(DirectCallStatusHttpTest::deafWork).thenAccept(result::setResult);
            }
            return result;
        }
    }

    @RestController
    static class ReactiveWorker {
        @PostMapping(NodeEndpoints.INVOKE)
        Mono<String> invoke(@RequestBody String body) {
            return switch (body) {
                case "block" -> DirectCalls.blocking(DirectCallStatusHttpTest::deafWork);
                case "timeout" -> DirectCalls.blocking(DirectCallStatusHttpTest::deafWork).timeout(Duration.ofMillis(200));
                case "undeclared" -> Mono.fromCallable(DirectCallStatusHttpTest::deafWork).subscribeOn(Schedulers.boundedElastic());
                case "fail" -> Mono.error(new IllegalStateException("handler failed"));
                default -> Mono.just("ok");
            };
        }

        @PostMapping(value = NodeEndpoints.STREAM, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        Flux<String> stream(@RequestBody String body) {
            return Flux.interval(Duration.ofMillis(20)).map(String::valueOf).doOnSubscribe(s -> started.countDown());
        }
    }

    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    ConfigurableApplicationContext context;
    int port;

    void start(WebApplicationType type, String capabilities) {
        started = new CountDownLatch(1);
        release = new CountDownLatch(1);
        context = new SpringApplicationBuilder(type == WebApplicationType.SERVLET ? ServletNode.class : ReactiveNode.class).web(type)
                .properties("server.port=0", "server.address=127.0.0.1", "infra.node.api-key=" + KEY, "infra.node.capabilities=" + capabilities).run();
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    @AfterEach
    void stop() {
        release.countDown();
        context.close();
    }

    HttpRequest call(String path, String callId, String token, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "text/plain").header(NodeApiKeyPolicy.API_KEY_HEADER, KEY).POST(HttpRequest.BodyPublishers.ofString(body));
        if (callId != null) request.header(NodeEndpoints.WORKER_CALL_ID_HEADER, callId);
        if (token != null) request.header(NodeEndpoints.WORKER_CALL_TOKEN_HEADER, token);
        return request.build();
    }

    int send(String path, String callId, String token, String body) throws Exception {
        return http.send(call(path, callId, token, body), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    HttpResponse<String> ask(String callId, String token, String key) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/calls/" + callId)).GET();
        if (key != null) request.header(NodeApiKeyPolicy.API_KEY_HEADER, key);
        if (token != null) request.header(NodeEndpoints.WORKER_CALL_TOKEN_HEADER, token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    String status(String callId) throws Exception {
        HttpResponse<String> response = ask(callId, TOKEN, KEY);
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body().replaceAll(".*\"status\":\"([A-Z]+)\".*", "$1");
    }

    void awaitStatus(String callId, String expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!status(callId).equals(expected)) {
            assertThat(System.nanoTime()).as("status stays " + status(callId)).isLessThan(end);
            Thread.sleep(20);
        }
    }

    /** Starts the call and drops its connection once the handler runs, as a killed Console does. */
    void startThenDisconnect(String path, String callId, String body) throws Exception {
        CompletableFuture<HttpResponse<String>> pending = http.sendAsync(call(path, callId, TOKEN, body), HttpResponse.BodyHandlers.ofString());
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(status(callId)).isEqualTo("RUNNING");
        pending.cancel(true);
        Thread.sleep(300);
    }

    @ParameterizedTest
    @EnumSource(value = WebApplicationType.class, names = {"SERVLET", "REACTIVE"})
    void statusOfACall_onlyWithItsTokenAndTheNodeKey(WebApplicationType type, CapturedOutput output) throws Exception {
        start(type, "DIRECT_WORKER_CALL_STATUS");
        String id = UUID.randomUUID().toString();
        assertThat(status(id)).isEqualTo("UNKNOWN");
        assertThat(send(NodeEndpoints.INVOKE, id, TOKEN, "x")).isEqualTo(200);
        assertThat(status(id)).isEqualTo("FINISHED");
        assertThat(ask(id, "b".repeat(43), KEY).body()).contains("UNKNOWN");
        assertThat(ask(id, TOKEN, null).statusCode()).isEqualTo(401);
        assertThat(ask(id, TOKEN, UUID.randomUUID().toString()).statusCode()).isEqualTo(401);
        assertThat(ask(id, null, KEY).statusCode()).isEqualTo(400);
        assertThat(ask(id, "short", KEY).statusCode()).isEqualTo(400);
        assertThat(ask("not-a-uuid", TOKEN, KEY).statusCode()).isEqualTo(400);

        assertThat(send(NodeEndpoints.INVOKE, id, TOKEN, "x")).as("an id is used once").isEqualTo(409);
        String failed = UUID.randomUUID().toString();
        assertThat(send(NodeEndpoints.INVOKE, failed, TOKEN, "fail")).isEqualTo(500);
        assertThat(status(failed)).isEqualTo("FINISHED");
        String untracked = UUID.randomUUID().toString();
        assertThat(send(NodeEndpoints.INVOKE, untracked, null, "x")).as("no token: served as before").isEqualTo(200);
        assertThat(status(untracked)).isEqualTo("UNKNOWN");
        assertThat(output.getAll()).doesNotContain(TOKEN);
    }

    @ParameterizedTest
    @EnumSource(value = WebApplicationType.class, names = {"SERVLET", "REACTIVE"})
    void handlerThatOutlivesItsCaller_isRunningUntilItReallyReturns(WebApplicationType type) throws Exception {
        start(type, "DIRECT_WORKER_CALL_STATUS");
        String id = UUID.randomUUID().toString();
        startThenDisconnect(NodeEndpoints.INVOKE, id, "block");
        assertThat(status(id)).isEqualTo("RUNNING");
        release.countDown();
        awaitStatus(id, "FINISHED");
    }

    @Test
    void reactiveBlockingWork_outlivesItsOwnTimeoutAnswer() throws Exception {
        start(WebApplicationType.REACTIVE, "DIRECT_WORKER_CALL_STATUS");
        String id = UUID.randomUUID().toString();
        assertThat(send(NodeEndpoints.INVOKE, id, TOKEN, "timeout")).isEqualTo(500);
        assertThat(status(id)).isEqualTo("RUNNING");
        release.countDown();
        awaitStatus(id, "FINISHED");
    }

    @Test
    void reactiveCancel_withoutKnowingTheWork_isUnknown_neverFinished() throws Exception {
        start(WebApplicationType.REACTIVE, "DIRECT_WORKER_CALL_STATUS");
        String id = UUID.randomUUID().toString();
        startThenDisconnect(NodeEndpoints.INVOKE, id, "undeclared");
        awaitStatus(id, "UNKNOWN");
        release.countDown();
        Thread.sleep(300);
        assertThat(status(id)).isEqualTo("UNKNOWN");
    }

    @Test
    void reactiveStream_endsWithItsCancel() throws Exception {
        start(WebApplicationType.REACTIVE, "DIRECT_WORKER_CALL_STATUS");
        String id = UUID.randomUUID().toString();
        startThenDisconnect(NodeEndpoints.STREAM, id, "x");
        awaitStatus(id, "FINISHED");
    }

    @Test
    void servletAsync_finishesWhenItCompletes_butATimeoutIsUnknown() throws Exception {
        start(WebApplicationType.SERVLET, "DIRECT_WORKER_CALL_STATUS");
        String id = UUID.randomUUID().toString();
        CompletableFuture<HttpResponse<String>> pending = http.sendAsync(call(NodeEndpoints.INVOKE_V2, id, TOKEN, "x"), HttpResponse.BodyHandlers.ofString());
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(status(id)).isEqualTo("RUNNING");
        release.countDown();
        assertThat(pending.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        awaitStatus(id, "FINISHED");

        String timedOut = UUID.randomUUID().toString();
        assertThat(send(NodeEndpoints.INVOKE_V2, timedOut, TOKEN, "timeout")).isEqualTo(503);
        awaitStatus(timedOut, "UNKNOWN");
    }

    @ParameterizedTest
    @EnumSource(value = WebApplicationType.class, names = {"SERVLET", "REACTIVE"})
    void undeclared_noEndpoint_andNothingIsTracked(WebApplicationType type) throws Exception {
        start(type, "");
        String id = UUID.randomUUID().toString();
        assertThat(send(NodeEndpoints.INVOKE, id, TOKEN, "x")).isEqualTo(200);
        assertThat(send(NodeEndpoints.INVOKE, id, TOKEN, "x")).isEqualTo(200);
        assertThat(ask(id, TOKEN, KEY).statusCode()).isEqualTo(404);
        assertThat(context.getBeansOfType(DirectCallRegistry.class)).isEmpty();
    }
}
