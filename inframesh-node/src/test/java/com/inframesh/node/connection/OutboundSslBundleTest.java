package com.inframesh.node.connection;

import com.inframesh.node.autoconfigure.OutboundNodeConnectionAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code inframesh.node.outbound.ssl-bundle} against a real TLS server (I2). All key material is generated per run with the
 * JDK's own {@code keytool} into a temp directory - nothing is stored in the repository.
 */
class OutboundSslBundleTest {

    private static final String PASSWORD = "changeit";

    @TempDir
    static Path dir;

    private FakeConsoleServer server;

    @BeforeAll
    static void createKeyMaterial() throws Exception {
        ca("ca");
        ca("other-ca");
        issue("ca", "server", "ip:127.0.0.1");
        issue("ca", "wrong-host", "dns:console.invalid");
        issue("ca", "client", null);
        issue("other-ca", "foreign-client", null);
        trustStore("ca");
        trustStore("other-ca");
        pem("client");
    }

    @AfterEach
    void closeServer() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void noBundle_keepsTheJvmDefault_whichDoesNotTrustAPrivateCa() throws Exception {
        startServer("server", false);
        run(List.of(), connection -> assertHandshakeFails(connection));
    }

    @Test
    void bundleWithThePrivateCa_connectsOverTls_withTheUsualHandshakeHeaders() throws Exception {
        startServer("server", false);
        run(bundle("ca-trust", null), connection -> {
            Map<String, String> headers = awaitHandshake();
            assertThat(headers.get(WebSocketOutboundNodeConnection.NODE_CREDENTIAL_HEADER)).isEqualTo("test-credential");
            awaitConnected(connection);
        });
    }

    @Test
    void bundleTrustingAnotherCa_failsTheHandshake() throws Exception {
        startServer("server", false);
        run(bundle("other-ca-trust", null), connection -> assertHandshakeFails(connection));
    }

    @Test
    void hostnameMismatch_failsTheHandshake_evenWithATrustedCa() throws Exception {
        startServer("wrong-host", false); // trusted CA, but the certificate names console.invalid, not 127.0.0.1
        run(bundle("ca-trust", null), connection -> assertHandshakeFails(connection));
    }

    @Test
    void clientCertificate_isPresentedForMutualTls_andAMissingOrForeignOneIsRejected() throws Exception {
        startServer("server", true);
        run(bundle("ca-trust", "client"), connection -> {
            assertThat(awaitHandshake()).as("correct client certificate").isNotNull();
            awaitConnected(connection);
        });
        run(bundle("ca-trust", null), connection -> assertHandshakeFails(connection));
        run(bundle("ca-trust", "foreign-client"), connection -> assertHandshakeFails(connection));
    }

    @Test
    void reconnect_afterTheConnectionIsClosed_usesTheBundleAgain() throws Exception {
        startServer("server", true);
        run(bundle("ca-trust", "client"), connection -> {
            assertThat(awaitHandshake()).isNotNull();
            awaitConnected(connection);
            server.closeCurrentConnection(1011, "restart");
            assertThat(awaitHandshake()).as("reconnected over mutual TLS").isNotNull();
            awaitConnected(connection);
        });
    }

    // PEM bundles (spring.ssl.bundle.pem.*) - same contract as the PKCS12 cases above, through the same SslBundle API.

    @Test
    void pemBundle_trustsThePrivateCa_withTheUsualHandshakeHeaders() throws Exception {
        startServer("server", false);
        run(pemBundle(null), connection -> {
            Map<String, String> headers = awaitHandshake();
            assertThat(headers.get(WebSocketOutboundNodeConnection.NODE_CREDENTIAL_HEADER)).isEqualTo("test-credential");
            assertThat(headers.get(WebSocketOutboundNodeConnection.SDK_VERSION_HEADER)).isEqualTo(WebSocketOutboundNodeConnection.SDK_VERSION);
            awaitConnected(connection);
        });
    }

    @Test
    void pemBundle_keepsHostnameVerification() throws Exception {
        startServer("wrong-host", false);
        run(pemBundle(null), connection -> assertHandshakeFails(connection));
    }

    @Test
    void pemBundle_presentsItsClientCertificateForMutualTls() throws Exception {
        startServer("server", true);
        run(pemBundle("client"), connection -> {
            assertThat(awaitHandshake()).as("PEM client certificate accepted").isNotNull();
            awaitConnected(connection);
        });
        run(pemBundle(null), connection -> assertHandshakeFails(connection));
    }

    @Test
    void unknownBundle_failsStartup() {
        runner("https://127.0.0.1:1", List.of("inframesh.node.outbound.ssl-bundle=missing"))
                .run(context -> assertThat(context).hasFailed().getFailure().hasRootCauseInstanceOf(NoSuchSslBundleException.class));
    }

    @Test
    void bundleWithAPlainConsoleUrl_failsStartup() {
        List<String> properties = new ArrayList<>(bundle("ca-trust", null));
        runner("http://127.0.0.1:1", properties)
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("not https / wss"));
    }

    @Test
    void bundleOptions_failStartup_insteadOfBeingIgnored() {
        List<String> properties = new ArrayList<>(bundle("ca-trust", null));
        properties.add("spring.ssl.bundle.jks.outbound.options.enabled-protocols=TLSv1.3");
        runner("https://127.0.0.1:1", properties)
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("options"));
    }

    // ------------------------------------------------------------------

    private void run(List<String> properties, ThrowingConsumer test) {
        runner(server.baseUrl(), properties).run(context -> {
            assertThat(context).hasNotFailed();
            test.accept((WebSocketOutboundNodeConnection) context.getBean(OutboundNodeConnection.class));
        });
    }

    private static ApplicationContextRunner runner(String consoleUrl, List<String> properties) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, OutboundNodeConnectionAutoConfiguration.class))
                .withPropertyValues(
                        "inframesh.node.connection-mode=OUTBOUND",
                        "inframesh.node.console-url=" + consoleUrl,
                        "inframesh.node.node-id=1b4e28ba-2fa1-11d2-883f-0016d3cca427",
                        "inframesh.node.credential=test-credential",
                        "inframesh.node.outbound.reconnect.initial-delay=50ms",
                        "inframesh.node.outbound.reconnect.max-delay=100ms")
                .withPropertyValues(properties.toArray(String[]::new));
    }

    private static List<String> bundle(String trustStore, String keyStore) {
        List<String> properties = new ArrayList<>(List.of(
                "inframesh.node.outbound.ssl-bundle=outbound",
                "spring.ssl.bundle.jks.outbound.truststore.location=file:" + dir.resolve(trustStore + ".p12"),
                "spring.ssl.bundle.jks.outbound.truststore.password=" + PASSWORD,
                "spring.ssl.bundle.jks.outbound.truststore.type=PKCS12"));
        if (keyStore != null) {
            properties.add("spring.ssl.bundle.jks.outbound.keystore.location=file:" + dir.resolve(keyStore + ".p12"));
            properties.add("spring.ssl.bundle.jks.outbound.keystore.password=" + PASSWORD);
            properties.add("spring.ssl.bundle.jks.outbound.keystore.type=PKCS12");
        }
        return properties;
    }

    private static List<String> pemBundle(String client) {
        List<String> properties = new ArrayList<>(List.of(
                "inframesh.node.outbound.ssl-bundle=outbound",
                "spring.ssl.bundle.pem.outbound.truststore.certificate=file:" + dir.resolve("ca.pem")));
        if (client != null) {
            properties.add("spring.ssl.bundle.pem.outbound.keystore.certificate=file:" + dir.resolve(client + "-chain.pem"));
            properties.add("spring.ssl.bundle.pem.outbound.keystore.private-key=file:" + dir.resolve(client + "-key.pem"));
        }
        return properties;
    }

    /** Writes the keytool-made key pair as PEM (certificate chain + unencrypted PKCS#8 key) - JDK only, temp dir only. */
    private static void pem(String name) throws Exception {
        KeyStore store = load(name);
        java.util.Base64.Encoder base64 = java.util.Base64.getMimeEncoder(64, "\n".getBytes());
        StringBuilder chain = new StringBuilder();
        for (java.security.cert.Certificate certificate : store.getCertificateChain(name)) {
            chain.append("-----BEGIN CERTIFICATE-----\n").append(base64.encodeToString(certificate.getEncoded())).append("\n-----END CERTIFICATE-----\n");
        }
        Files.writeString(dir.resolve(name + "-chain.pem"), chain);
        byte[] key = store.getKey(name, PASSWORD.toCharArray()).getEncoded();
        Files.writeString(dir.resolve(name + "-key.pem"),
                "-----BEGIN PRIVATE KEY-----\n" + base64.encodeToString(key) + "\n-----END PRIVATE KEY-----\n");
    }

    private void startServer(String certificate, boolean needClientAuth) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(load(certificate), PASSWORD.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(load("ca-trust"));
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        SSLServerSocket socket = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        socket.setNeedClientAuth(needClientAuth);
        server = new FakeConsoleServer(socket, "https");
    }

    private Map<String, String> awaitHandshake() throws InterruptedException {
        Map<String, String> headers = server.awaitHandshakeHeaders(10);
        assertThat(headers).as("WebSocket handshake request reached the server over TLS").isNotNull();
        return headers;
    }

    private void assertHandshakeFails(WebSocketOutboundNodeConnection connection) throws Exception {
        // A scheduled reconnect means the attempt has finished, and failed.
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (connection.lastReconnectDelayMillis() == -1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(connection.lastReconnectDelayMillis()).as("the TLS handshake failed and a reconnect was scheduled").isNotEqualTo(-1);
        assertThat(connection.isConnected()).isFalse();
        assertThat(server.awaitHandshakeHeaders(0)).as("no WebSocket request got past TLS").isNull();
    }

    private static void awaitConnected(WebSocketOutboundNodeConnection connection) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!connection.isConnected() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(connection.isConnected()).isTrue();
    }

    private static KeyStore load(String name) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve(name + ".p12"))) {
            store.load(in, PASSWORD.toCharArray());
        }
        return store;
    }

    // keytool (part of every JDK) - no certificate library dependency.

    private static void ca(String name) throws Exception {
        keytool("-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + name,
                "-ext", "bc:c", "-validity", "2", "-keystore", p12(name));
        keytool("-exportcert", "-rfc", "-alias", name, "-keystore", p12(name), "-file", dir.resolve(name + ".pem").toString());
    }

    private static void issue(String ca, String name, String san) throws Exception {
        keytool("-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + name,
                "-validity", "2", "-keystore", p12(name));
        String csr = dir.resolve(name + ".csr").toString();
        String crt = dir.resolve(name + ".crt").toString();
        keytool("-certreq", "-alias", name, "-keystore", p12(name), "-file", csr);
        List<String> gencert = new ArrayList<>(List.of("-gencert", "-alias", ca, "-keystore", p12(ca), "-infile", csr, "-outfile", crt,
                "-rfc", "-validity", "2"));
        if (san != null) {
            gencert.addAll(List.of("-ext", "san=" + san));
        }
        keytool(gencert.toArray(String[]::new));
        keytool("-importcert", "-noprompt", "-alias", ca, "-file", dir.resolve(ca + ".pem").toString(), "-keystore", p12(name));
        keytool("-importcert", "-alias", name, "-file", crt, "-keystore", p12(name));
    }

    private static void trustStore(String ca) throws Exception {
        keytool("-importcert", "-noprompt", "-alias", ca, "-file", dir.resolve(ca + ".pem").toString(), "-keystore", p12(ca + "-trust"));
    }

    private static String p12(String name) {
        return dir.resolve(name + ".p12").toString();
    }

    private static void keytool(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString()));
        command.addAll(List.of(args));
        command.addAll(List.of("-storetype", "PKCS12", "-storepass", PASSWORD));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as("keytool %s: %s", args[0], output).isZero();
    }

    @FunctionalInterface
    private interface ThrowingConsumer {
        void accept(WebSocketOutboundNodeConnection connection) throws Exception;
    }
}
