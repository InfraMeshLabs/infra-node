package com.inframesh.node.filter;

import com.inframesh.node.controller.NodeEndpoints;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static com.inframesh.node.filter.NodeApiKeyHttpTest.KEY;
import static com.inframesh.node.filter.NodeApiKeyHttpTest.port;
import static com.inframesh.node.filter.NodeApiKeyHttpTest.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Boundary cases on real servers: internal dispatch (FORWARD / INCLUDE / ERROR), context path / WebFlux base path, CORS
 * preflight, Actuator (same port and a separate management port), and public-path patterns that must not open the node API.
 */
class NodeApiKeyBoundaryHttpTest {

    static final AtomicInteger PROTECTED_CALLS = new AtomicInteger();

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({ApiEndpoints.class, DispatchEndpoints.class})
    static class ServletNode {
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(ApiEndpoints.class)
    static class ReactiveNode {
    }

    @RestController
    static class ApiEndpoints {
        @PostMapping(NodeEndpoints.INVOKE_V3)
        String invoke() {
            PROTECTED_CALLS.incrementAndGet();
            return "ok";
        }

        @GetMapping("/public/ping")
        String ping() {
            return "pong";
        }

        @GetMapping("/custom/fail")
        String fail() {
            throw new IllegalStateException("boom");
        }
    }

    // Servlet-only internal dispatch from a public path to a protected handler.
    @Controller
    static class DispatchEndpoints {
        @PostMapping("/public/forward")
        String forward() {
            return "forward:" + NodeEndpoints.INVOKE_V3;
        }

        @PostMapping("/public/include")
        void include(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
            RequestDispatcher dispatcher = request.getRequestDispatcher(NodeEndpoints.INVOKE_V3);
            dispatcher.include(request, response);
        }
    }

    static ConfigurableApplicationContext start(Class<?> source, WebApplicationType type, String... extra) {
        String[] properties = new String[extra.length + 3];
        properties[0] = "server.port=0";
        properties[1] = "server.address=127.0.0.1";
        properties[2] = "infra.node.api-key=" + KEY;
        System.arraycopy(extra, 0, properties, 3, extra.length);
        return new SpringApplicationBuilder(source).web(type).properties(properties).run();
    }

    @Test
    void servletInternalDispatch_fromAPublicPath_isDecidedAgainOnItsTarget() throws IOException {
        try (ConfigurableApplicationContext context = start(ServletNode.class, WebApplicationType.SERVLET,
                "infra.node.public-paths=/public/**")) {
            int port = port(context);
            int before = PROTECTED_CALLS.get();
            assertThat(status(port, "POST", "/public/forward", null)).as("forward without key").isEqualTo(401);
            // An INCLUDE cannot change the status of the including response; the target handler is simply not run.
            status(port, "POST", "/public/include", null);
            assertThat(PROTECTED_CALLS.get()).as("protected handler not reached through an internal dispatch").isEqualTo(before);

            assertThat(status(port, "POST", "/public/forward", KEY)).as("forward with key").isEqualTo(200);
            assertThat(PROTECTED_CALLS.get()).isEqualTo(before + 1);
        }
    }

    @Test
    void servletErrorDispatch_neverOpensAPath() throws IOException {
        try (ConfigurableApplicationContext context = start(ServletNode.class, WebApplicationType.SERVLET)) {
            int port = port(context);
            assertThat(status(port, "GET", "/error", null)).as("/error requested directly").isEqualTo(401);
            assertThat(status(port, "GET", "/custom/fail", null)).as("failing handler without key").isEqualTo(401);
            assertThat(status(port, "GET", "/custom/fail", KEY)).as("admitted request still gets its error page").isEqualTo(500);
        }
    }

    @Test
    void servletContextPath_publicPathsAreRelativeToTheApplication() throws IOException {
        try (ConfigurableApplicationContext context = start(ServletNode.class, WebApplicationType.SERVLET,
                "server.servlet.context-path=/node", "infra.node.public-paths=/public/ping")) {
            int port = port(context);
            int before = PROTECTED_CALLS.get();
            assertThat(status(port, "GET", "/node/public/ping", null)).isEqualTo(200);
            assertThat(status(port, "POST", "/node" + NodeEndpoints.INVOKE_V3, null)).isEqualTo(401);
            assertThat(status(port, "POST", "/node" + NodeEndpoints.INVOKE_V3, KEY)).isEqualTo(200);
            assertThat(status(port, "POST", NodeEndpoints.INVOKE_V3, null)).as("outside the context path").isNotEqualTo(200);
            assertThat(status(port, "GET", "/node/%61pi/v3/invoke", null)).isEqualTo(400);
            assertThat(PROTECTED_CALLS.get()).isEqualTo(before + 1);
        }
    }

    @Test
    void webfluxBasePath_publicPathsAreRelativeToTheApplication() throws IOException {
        try (ConfigurableApplicationContext context = start(ReactiveNode.class, WebApplicationType.REACTIVE,
                "spring.webflux.base-path=/node", "infra.node.public-paths=/public/ping")) {
            int port = port(context);
            int before = PROTECTED_CALLS.get();
            assertThat(status(port, "GET", "/node/public/ping", null)).isEqualTo(200);
            assertThat(status(port, "POST", "/node" + NodeEndpoints.INVOKE_V3, null)).isEqualTo(401);
            assertThat(status(port, "POST", "/node" + NodeEndpoints.INVOKE_V3, KEY)).isEqualTo(200);
            assertThat(status(port, "POST", NodeEndpoints.INVOKE_V3, null)).as("outside the base path").isNotEqualTo(200);
            assertThat(PROTECTED_CALLS.get()).isEqualTo(before + 1);
        }
    }

    @Test
    void corsPreflight_isNotAnExceptionToAuthentication() throws IOException {
        for (WebApplicationType type : new WebApplicationType[]{WebApplicationType.SERVLET, WebApplicationType.REACTIVE}) {
            try (ConfigurableApplicationContext context = start(type == WebApplicationType.SERVLET ? ServletNode.class : ReactiveNode.class, type)) {
                assertThat(preflight(port(context))).as(type.name()).isEqualTo(401);
            }
        }
    }

    @Test
    void actuatorOnTheApplicationPort_needsTheKeyUnlessListed() throws IOException {
        for (WebApplicationType type : new WebApplicationType[]{WebApplicationType.SERVLET, WebApplicationType.REACTIVE}) {
            try (ConfigurableApplicationContext context = start(type == WebApplicationType.SERVLET ? ServletNode.class : ReactiveNode.class, type,
                    "management.endpoints.web.exposure.include=health,env", "infra.node.public-paths=/actuator/health")) {
                int port = port(context);
                assertThat(status(port, "GET", "/actuator/health", null)).as(type + " listed").isEqualTo(200);
                assertThat(status(port, "GET", "/actuator/env", null)).as(type + " not listed").isEqualTo(401);
                assertThat(status(port, "GET", "/actuator", null)).as(type + " index").isEqualTo(401);
                assertThat(status(port, "GET", "/actuator/env", KEY)).as(type + " with key").isEqualTo(200);
            }
        }
    }

    @Test
    void separateManagementPort_isOutsideTheNodeFilter_documentedBoundary() throws IOException {
        // Spring Boot serves a separate management port from a child context; the node filter guards the application port only.
        // The operator must bind / firewall that port (see README). This test pins the behavior so a change is noticed.
        try (ConfigurableApplicationContext context = start(ServletNode.class, WebApplicationType.SERVLET,
                "management.server.port=0", "management.server.address=127.0.0.1", "management.endpoints.web.exposure.include=health")) {
            int managementPort = context.getEnvironment().getProperty("local.management.port", Integer.class);
            assertThat(status(managementPort, "GET", "/actuator/health", null)).isEqualTo(200);
            assertThat(status(port(context), "GET", "/actuator/health", null)).as("application port").isNotEqualTo(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/{*rest}", "/api/{*rest}", "/ap?/**", "/a*/**", "/{segment}/v3/invoke", "/api/{v}/{op}",
            "/api/v3/*", "/api", "/api/v1/{name}", "/api/v7/invoke", "/{x:[a-z]+}/v9/route", "/**/health"})
    void publicPaths_thatCouldMatchTheNodeApi_failStartup(String pattern) {
        assertThatThrownBy(() -> start(ServletNode.class, WebApplicationType.SERVLET, "infra.node.public-paths=" + pattern))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/public/**", "/docs/{name}", "/API/v1/health"})
    void narrowPublicPaths_areAccepted(String pattern) {
        start(ServletNode.class, WebApplicationType.SERVLET, "infra.node.public-paths=" + pattern).close();
    }

    private static int preflight(int port) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            String request = "OPTIONS " + NodeEndpoints.INVOKE_V3 + " HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: http://example.test\r\n"
                    + "Access-Control-Request-Method: POST\r\nAccess-Control-Request-Headers: x-infra-api-key\r\nConnection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = in.read()) != -1 && b != '\n') {
                line.append((char) b);
            }
            return Integer.parseInt(line.toString().split(" ")[1]);
        }
    }
}
