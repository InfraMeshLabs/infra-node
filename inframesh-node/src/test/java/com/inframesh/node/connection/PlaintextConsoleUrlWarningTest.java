package com.inframesh.node.connection;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PlaintextConsoleUrlWarningTest {

    @ParameterizedTest
    @ValueSource(strings = {"http://console.internal:8080", "ws://10.0.0.5:8080", "HTTP://Console.Example", "http://[2001:db8::1]:8080"})
    void plaintextToNonLoopback_warns(String url) {
        assertThat(WebSocketOutboundNodeConnection.plaintextConsoleUrlWarning(url)).contains("plaintext").contains("https / wss");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://console.example", "wss://console.example", "http://localhost:8080", "ws://127.0.0.1:8080",
            "http://127.10.0.1", "http://[::1]:8080", "http://app.localhost", "not a url", ""})
    void tlsLoopbackOrUnparsable_doesNotWarn(String url) {
        assertThat(WebSocketOutboundNodeConnection.plaintextConsoleUrlWarning(url)).isNull();
    }

    @org.junit.jupiter.api.Test
    void warning_neverCarriesUserInfoPathOrQuery() {
        String warning = WebSocketOutboundNodeConnection.plaintextConsoleUrlWarning("http://user:s3cret-pass@console.internal:8080/base?token=abc#frag");
        assertThat(warning).contains("console.internal:8080")
                .doesNotContain("user").doesNotContain("s3cret-pass").doesNotContain("token").doesNotContain("abc").doesNotContain("/base");
    }

    @org.junit.jupiter.api.Test
    void nullUrl_doesNotWarn() {
        assertThat(WebSocketOutboundNodeConnection.plaintextConsoleUrlWarning(null)).isNull();
    }
}
