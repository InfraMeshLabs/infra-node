package com.inframesh.node.router;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.filter.NodeApiKeyPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The DIRECT route cancel contract over real HTTP: a Tomcat Router declaring DIRECT_ROUTE_CANCEL, built from the SDK auto-configuration. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class DirectRouteCancelHttpTest {

    static final String KEY = "1b4e28ba-2fa1-11d2-883f-0016d3cca427";
    static final String BLOCK = "block";
    static final String FAIL = "fail";

    static volatile CountDownLatch handlerStarted = new CountDownLatch(1);
    static final AtomicBoolean handlerInterrupted = new AtomicBoolean();
    static final AtomicInteger handlerCalls = new AtomicInteger();

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(TestRouter.class)
    static class TestNode {
    }

    // A synchronous Router handler, as the Java Router examples have: it blocks until interrupted when asked to.
    @RestController
    static class TestRouter {
        @PostMapping({NodeEndpoints.ROUTE, NodeEndpoints.ROUTE_V2})
        String route(@org.springframework.web.bind.annotation.RequestBody String body) {
            handlerCalls.incrementAndGet();
            if (body.contains(FAIL)) {
                throw new IllegalStateException("handler failed");
            }
            if (body.contains(BLOCK)) {
                handlerStarted.countDown();
                try {
                    new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    handlerInterrupted.set(true);
                }
            }
            return "{\"workerId\":1}";
        }
    }

    static ConfigurableApplicationContext start(WebApplicationType type, String capabilities) {
        return new SpringApplicationBuilder(TestNode.class).web(type).properties("server.port=0", "server.address=127.0.0.1",
                "infra.node.api-key=" + KEY, "infra.node.capabilities=" + capabilities).run();
    }

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    ConfigurableApplicationContext context;
    int port;

    @BeforeAll
    void startRouter() {
        context = start(WebApplicationType.SERVLET, "DIRECT_ROUTE_CANCEL");
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    @AfterAll
    void stopRouter() {
        context.close();
    }

    HttpRequest.Builder post(String path, String apiKey, String callId, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (apiKey != null) request.header(NodeApiKeyPolicy.API_KEY_HEADER, apiKey);
        if (callId != null) request.header(NodeEndpoints.ROUTE_CALL_ID_HEADER, callId);
        return request;
    }

    HttpResponse<String> send(String path, String apiKey, String callId, String body) throws Exception {
        return http.send(post(path, apiKey, callId, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> cancel(String apiKey, String callId) throws Exception {
        return send(NodeEndpoints.ROUTE_CANCEL, apiKey, callId, "");
    }

    DirectRouteRegistry registry() {
        return context.getBean(DirectRouteRegistry.class);
    }

    @Test
    void cancelInterruptsTheRunningRouteCall() throws Exception {
        for (String path : new String[]{NodeEndpoints.ROUTE, NodeEndpoints.ROUTE_V2}) {
            handlerStarted = new CountDownLatch(1);
            handlerInterrupted.set(false);
            String call = UUID.randomUUID().toString();
            CompletableFuture<HttpResponse<String>> route = http.sendAsync(post(path, KEY, call, BLOCK).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(handlerStarted.await(5, TimeUnit.SECONDS)).isTrue();

            HttpResponse<String> cancelled = cancel(KEY, call);
            assertThat(cancelled.statusCode()).isEqualTo(200);
            assertThat(cancelled.body()).contains("\"CANCEL_REQUESTED\"");
            assertThat(route.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);   // the handler decided what to answer
            assertThat(handlerInterrupted).isTrue();

            assertThat(cancel(KEY, call).body()).contains("\"NOT_RUNNING\"");      // ended: idempotent, nothing to signal
            assertThat(registry().runningCount()).isZero();
        }
    }

    @Test
    void cancelBeforeTheCallArrivesRefusesItWithoutRunningTheHandler() throws Exception {
        String call = UUID.randomUUID().toString();
        assertThat(cancel(KEY, call).body()).contains("\"NOT_RUNNING\"");
        int before = handlerCalls.get();
        assertThat(send(NodeEndpoints.ROUTE, KEY, call, "{}").statusCode()).isEqualTo(409);
        assertThat(handlerCalls.get()).isEqualTo(before);
    }

    @Test
    void failedHandlerLeavesTheRegistry() throws Exception {
        assertThat(send(NodeEndpoints.ROUTE, KEY, UUID.randomUUID().toString(), FAIL).statusCode()).isEqualTo(500);
        assertThat(registry().runningCount()).isZero();
    }

    @Test
    void callsWithoutOrWithAMalformedIdAreServedUntracked() throws Exception {
        assertThat(send(NodeEndpoints.ROUTE, KEY, null, "{}").statusCode()).isEqualTo(200);
        assertThat(send(NodeEndpoints.ROUTE, KEY, "not-a-uuid", "{}").statusCode()).isEqualTo(200);
        assertThat(registry().runningCount()).isZero();
    }

    @Test
    void cancelNeedsTheApiKeyAndAWellFormedId(CapturedOutput output) throws Exception {
        String call = UUID.randomUUID().toString();
        assertThat(cancel(null, call).statusCode()).isEqualTo(401);
        assertThat(cancel(UUID.randomUUID().toString(), call).statusCode()).isEqualTo(401);
        assertThat(registry().tombstoneCount()).isZero();   // rejected before the registry
        assertThat(cancel(KEY, null).statusCode()).isEqualTo(400);
        assertThat(cancel(KEY, "../" + call).statusCode()).isEqualTo(400);
        assertThat(cancel(KEY, call).statusCode()).isEqualTo(200);
        // An unauthenticated route call carrying an id is not tracked either.
        assertThat(send(NodeEndpoints.ROUTE, null, UUID.randomUUID().toString(), "{}").statusCode()).isEqualTo(401);
        assertThat(output.getAll()).doesNotContain(KEY);
    }

    @Test
    void cancelPathCannotBeMadePublic() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(TestNode.class).web(WebApplicationType.SERVLET)
                .properties("server.port=0", "infra.node.api-key=" + KEY, "infra.node.public-paths=" + NodeEndpoints.ROUTE_CANCEL).run())
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nodeWithoutTheCapabilityServesNoCancelAndTracksNothing() throws Exception {
        try (ConfigurableApplicationContext worker = start(WebApplicationType.SERVLET, "STRUCTURED_OUTPUT_JSON_OBJECT")) {
            assertThat(worker.getBeanNamesForType(DirectRouteRegistry.class)).isEmpty();
            assertThat(worker.getBeanNamesForType(DirectRouteCallFilter.class)).isEmpty();
            int workerPort = ((WebServerApplicationContext) worker).getWebServer().getPort();
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + workerPort + NodeEndpoints.ROUTE_CANCEL))
                    .header(NodeApiKeyPolicy.API_KEY_HEADER, KEY).header(NodeEndpoints.ROUTE_CALL_ID_HEADER, UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(404);
        }
    }

    @Test
    void reactiveNodeCannotDeclareTheCapability() {
        assertThatThrownBy(() -> start(WebApplicationType.REACTIVE, "DIRECT_ROUTE_CANCEL"))
                .hasStackTraceContaining("DIRECT_ROUTE_CANCEL needs a Servlet");
    }
}
