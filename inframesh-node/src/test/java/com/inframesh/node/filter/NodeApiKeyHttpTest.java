package com.inframesh.node.filter;

import com.inframesh.node.controller.NodeEndpoints;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real HTTP requests (raw socket - the path goes on the wire exactly as written, no client normalization) against a Tomcat
 * (Servlet) and a Reactor Netty (WebFlux) node built from the SDK auto-configuration. Both stacks must decide the same way:
 * every path needs the key (SDK paths, future API versions, the application's own endpoints), only configured public paths are
 * open, ambiguous paths are rejected before they reach a handler.
 */
class NodeApiKeyHttpTest {

    static final String KEY = "1b4e28ba-2fa1-11d2-883f-0016d3cca427";
    static final AtomicInteger HANDLER_CALLS = new AtomicInteger();

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(TestEndpoints.class)
    static class TestNode {
    }

    @RestController
    static class TestEndpoints {
        @PostMapping({NodeEndpoints.INVOKE, NodeEndpoints.INVOKE_V2, NodeEndpoints.INVOKE_V3, NodeEndpoints.STREAM_V3,
                NodeEndpoints.ROUTE, NodeEndpoints.ROUTE_V2, "/api/v9/invoke"})
        String invoke() {
            HANDLER_CALLS.incrementAndGet();
            return "ok";
        }

        @GetMapping({"/custom/echo", "/public/ping"})
        String custom() {
            HANDLER_CALLS.incrementAndGet();
            return "ok";
        }
    }

    static ConfigurableApplicationContext start(WebApplicationType type, String... extraProperties) {
        String[] properties = new String[extraProperties.length + 3];
        properties[0] = "server.port=0";
        properties[1] = "server.address=127.0.0.1";
        properties[2] = "infra.node.api-key=" + KEY;
        System.arraycopy(extraProperties, 0, properties, 3, extraProperties.length);
        return new SpringApplicationBuilder(TestNode.class).web(type).properties(properties).run();
    }

    static int port(ConfigurableApplicationContext context) {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    /** Sends one HTTP/1.1 request over a raw socket and returns the status code. */
    static int status(int port, String method, String path, String apiKey) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            StringBuilder request = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                    .append("Host: 127.0.0.1\r\nConnection: close\r\n");
            if (apiKey != null) {
                request.append(NodeApiKeyPolicy.API_KEY_HEADER).append(": ").append(apiKey).append("\r\n");
            }
            if (method.equals("POST")) {
                request.append("Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            } else {
                request.append("\r\n");
            }
            OutputStream out = socket.getOutputStream();
            out.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1 && b != '\n') {
                line.write(b);
            }
            String statusLine = line.toString(StandardCharsets.ISO_8859_1);
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    abstract static class Stack {

        ConfigurableApplicationContext context;
        int port;

        abstract WebApplicationType type();

        @BeforeAll
        void startNode() {
            context = start(type(), "infra.node.public-paths=/public/ping");
            port = port(context);
        }

        @AfterAll
        void stopNode() {
            context.close();
        }

        @ParameterizedTest
        @ValueSource(strings = {NodeEndpoints.INVOKE, NodeEndpoints.INVOKE_V2, NodeEndpoints.INVOKE_V3, NodeEndpoints.STREAM_V3,
                NodeEndpoints.ROUTE, NodeEndpoints.ROUTE_V2, "/api/v9/invoke"})
        void apiPaths_requireTheKey_onEveryVersion(String path) throws IOException {
            int before = HANDLER_CALLS.get();
            assertThat(status(port, "POST", path, null)).as("no key").isEqualTo(401);
            assertThat(status(port, "POST", path, "")).as("empty key").isEqualTo(401);
            assertThat(status(port, "POST", path, "2b4e28ba-2fa1-11d2-883f-0016d3cca427")).as("wrong key").isEqualTo(401);
            assertThat(status(port, "POST", path, KEY.toUpperCase())).as("different spelling of the key").isEqualTo(401);
            assertThat(HANDLER_CALLS.get()).as("handler never reached without the key").isEqualTo(before);

            assertThat(status(port, "POST", path, KEY)).as("valid key").isEqualTo(200);
            assertThat(HANDLER_CALLS.get()).isEqualTo(before + 1);
        }

        @Test
        void health_keepsItsContract() throws IOException {
            assertThat(status(port, "GET", NodeEndpoints.HEALTH, null)).isEqualTo(401);
            assertThat(status(port, "GET", NodeEndpoints.HEALTH, KEY)).isEqualTo(200);
        }

        @Test
        void applicationEndpoints_areProtectedToo_unlessListedAsPublic() throws IOException {
            assertThat(status(port, "GET", "/custom/echo", null)).isEqualTo(401);
            assertThat(status(port, "GET", "/custom/echo", KEY)).isEqualTo(200);
            assertThat(status(port, "GET", "/public/ping", null)).isEqualTo(200);
        }

        @Test
        void unknownPaths_failClosed() throws IOException {
            assertThat(status(port, "GET", "/nothing/here", null)).isEqualTo(401);
            assertThat(status(port, "POST", "/api/v1/unknown", null)).isEqualTo(401);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/%61pi/v1/invoke", "/api/%76%31/invoke", "/api/v2/invok%65", "/api%2Fv2/invoke", "/api/v2%2finvoke",
                "//api/v2/invoke", "/api//v2/invoke", "/api/./v2/invoke", "/api/x/../v2/invoke", "/api/v2/invoke;x=1", "/api;/v2/invoke",
                "/api/v2/%2e%2e/v1/invoke", "/api/v2/invoke%00", "/api\\v2\\invoke", "/public/ping;x", "/%70ublic/ping", "/public/%2e/ping"})
        void ambiguousPaths_neverReachAHandler(String path) throws IOException {
            int before = HANDLER_CALLS.get();
            int withoutKey = status(port, "POST", path, null);
            int withKey = status(port, "POST", path, KEY);
            // 400 from the filter; the server may refuse some forms itself (400) before any filter runs.
            assertThat(withoutKey).as("without key: " + path).isEqualTo(400);
            assertThat(withKey).as("with key: " + path).isEqualTo(400);
            assertThat(HANDLER_CALLS.get()).isEqualTo(before);
        }

        @Test
        void nonAsciiUtf8Segments_stayUsable() throws IOException {
            // "/caf%C3%A9" is a legitimate encoded UTF-8 path: not ambiguous, so it is authenticated like any other path.
            assertThat(status(port, "GET", "/caf%C3%A9", null)).isEqualTo(401);
        }
    }

    @Nested
    class Servlet extends Stack {
        @Override
        WebApplicationType type() {
            return WebApplicationType.SERVLET;
        }
    }

    @Nested
    class Reactive extends Stack {
        @Override
        WebApplicationType type() {
            return WebApplicationType.REACTIVE;
        }
    }

    @Test
    void missingApiKey_rejectsEverything() throws IOException {
        for (WebApplicationType type : new WebApplicationType[]{WebApplicationType.SERVLET, WebApplicationType.REACTIVE}) {
            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TestNode.class).web(type)
                    .properties("server.port=0", "server.address=127.0.0.1").run()) {
                int port = port(context);
                assertThat(status(port, "GET", NodeEndpoints.HEALTH, null)).as(type.name()).isEqualTo(401);
                assertThat(status(port, "GET", NodeEndpoints.HEALTH, "null")).as(type.name()).isEqualTo(401);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/**", "/api/**", "/api/{version}/invoke", "/api/v2/**", "/api/v1/health", "/*/v1/route", "relative"})
    void publicPaths_cannotExposeTheNodeApi(String pattern) {
        assertThatThrownBy(() -> start(WebApplicationType.SERVLET, "infra.node.public-paths=" + pattern))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void filtersRunAheadOfApplicationFilters() {
        assertThat(NodeApiKeyPolicy.FILTER_ORDER).isLessThan(-100);
    }
}
