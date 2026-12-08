/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.conjure.java.okhttp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.api.config.ssl.SslConfiguration;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import io.undertow.Undertow;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Paths;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import okhttp3.ConnectionSpec;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.TlsVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Verifies that OkHttp clients apply the configured {@link TlsKeyExchangeMode} to their TLS connections. */
final class TlsKeyExchangeTest extends TestBase {

    private static final String HYBRID = "X25519MLKEM768";

    // IANA TLS Supported Groups registry values.
    private static final int X25519_ID = 0x001D;
    private static final int SECP256R1_ID = 0x0017;
    private static final int X25519MLKEM768_ID = 0x11EC;

    private static final int TLS_V1_3_ID = 0x0304;

    private static final int SUPPORTED_GROUPS_EXTENSION = 10;
    private static final int SUPPORTED_VERSIONS_EXTENSION = 43;
    private static final int KEY_SHARE_EXTENSION = 51;

    private static final SslConfiguration SERVER_SSL_CONFIG = SslConfiguration.of(
            Paths.get("src/test/resources/trustStore.jks"), Paths.get("src/test/resources/keyStore.jks"), "keystore");

    private final HostMetricsRegistry hostEventsSink = new HostMetricsRegistry();

    @Test
    void connectionSpecs_strictPq_onlyEnablesTls13() {
        assertThat(tlsVersions(TlsKeyExchangeMode.STRICT_PQ)).containsExactly(TlsVersion.TLS_1_3);
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void connectionSpecs_otherModes_enableTls12And13(TlsKeyExchangeMode mode) {
        assertThat(tlsVersions(mode)).containsExactly(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2);
    }

    @Test
    void socketFactory_equalityIncludesMode() {
        SSLSocketFactory delegate = SslSocketFactories.createSslSocketFactory(SERVER_SSL_CONFIG);
        for (TlsKeyExchangeMode mode : TlsKeyExchangeMode.values()) {
            for (TlsKeyExchangeMode other : TlsKeyExchangeMode.values()) {
                TlsKeyExchangeSslSocketFactory factory = new TlsKeyExchangeSslSocketFactory(delegate, mode);
                TlsKeyExchangeSslSocketFactory otherFactory = new TlsKeyExchangeSslSocketFactory(delegate, other);
                if (mode == other) {
                    assertThat(factory).isEqualTo(otherFactory).hasSameHashCodeAs(otherFactory);
                } else {
                    assertThat(factory).isNotEqualTo(otherFactory);
                }
            }
        }
    }

    @Test
    void socketFactory_classical_removesHybridGroup() throws IOException {
        assumeNamedGroupsSupported();
        // Simulates a JVM whose defaults prefer the hybrid group. JSSE accepts names it doesn't recognize here, so
        // this works on JDKs that predate JEP 527.
        SSLSocketFactory jvmConfiguredFactory = new NamedGroupsSocketFactory(
                SslSocketFactories.createSslSocketFactory(SERVER_SSL_CONFIG),
                new String[] {HYBRID, "x25519", "secp256r1"});
        SSLSocketFactory factory =
                new TlsKeyExchangeSslSocketFactory(jvmConfiguredFactory, TlsKeyExchangeMode.CLASSICAL);
        try (SSLSocket socket = (SSLSocket) factory.createSocket()) {
            assertThat(getNamedGroups(socket.getSSLParameters())).containsExactly("x25519", "secp256r1");
        }
    }

    @Test
    void socketFactory_closesSocketWhenModeCannotBeApplied() throws IOException {
        assumeNamedGroupsSupported();
        SSLSocketFactory jvmConfiguredFactory = new NamedGroupsSocketFactory(
                SslSocketFactories.createSslSocketFactory(SERVER_SSL_CONFIG), new String[] {HYBRID});
        List<Socket> created = new ArrayList<>();
        SSLSocketFactory recordingFactory = new ForwardingSslSocketFactory() {
            @Override
            SSLSocketFactory getDelegate() {
                return jvmConfiguredFactory;
            }

            @Override
            Socket wrap(Socket socket) {
                created.add(socket);
                return socket;
            }
        };
        SSLSocketFactory factory = new TlsKeyExchangeSslSocketFactory(recordingFactory, TlsKeyExchangeMode.CLASSICAL);
        assertThatThrownBy(factory::createSocket)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("CLASSICAL");
        assertThat(created)
                .singleElement()
                .satisfies(socket -> assertThat(socket.isClosed()).isTrue());
    }

    @Test
    void clientHello_default_preferPq_sendsHybridAndClassicalKeyShares() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(Optional.empty());
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .startsWith(X25519MLKEM768_ID, X25519_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID, X25519_ID);
        assertThat(supportedVersions(extensions.get(SUPPORTED_VERSIONS_EXTENSION)))
                .contains(TLS_V1_3_ID)
                .hasSizeGreaterThan(1);
    }

    @Test
    void clientHello_strictPq_offersOnlyHybridGroupAndTls13() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(Optional.of(TlsKeyExchangeMode.STRICT_PQ));
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION))).containsExactly(X25519MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID);
        assertThat(supportedVersions(extensions.get(SUPPORTED_VERSIONS_EXTENSION)))
                .containsExactly(TLS_V1_3_ID);
    }

    @Test
    void clientHello_classical_omitsHybridGroups() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(Optional.of(TlsKeyExchangeMode.CLASSICAL));
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .startsWith(X25519_ID, SECP256R1_ID)
                .doesNotContain(X25519MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519_ID, SECP256R1_ID);
    }

    @ParameterizedTest
    @EnumSource(TlsKeyExchangeMode.class)
    void request_succeedsInEveryMode(TlsKeyExchangeMode mode) throws Exception {
        assumeHybridGroupEnabledByDefault();
        Set<SocketAddress> connections = ConcurrentHashMap.newKeySet();
        Undertow server = startServer(connections);
        try {
            OkHttpClient client = client(createTestConfig(serverUrl(server)), Optional.of(mode));
            assertThat(get(client, serverUrl(server))).isEqualTo(200);
        } finally {
            server.stop();
        }
    }

    /** All OkHttp clients share a connection pool, so connections must only be reused by clients in the same mode. */
    @Test
    void clientsInDifferentModes_doNotShareConnections() throws Exception {
        Set<SocketAddress> connections = ConcurrentHashMap.newKeySet();
        Undertow server = startServer(connections);
        try {
            String url = serverUrl(server);
            // Clients only share connections if their socket factories are equal, so use the same configuration.
            ClientConfiguration config = createTestConfig(url);
            OkHttpClient preferPq = client(config, Optional.of(TlsKeyExchangeMode.PREFER_PQ));
            OkHttpClient defaultMode = client(config, Optional.empty());
            OkHttpClient classical = client(config, Optional.of(TlsKeyExchangeMode.CLASSICAL));
            assertThat(get(preferPq, url)).isEqualTo(200);
            assertThat(get(defaultMode, url)).isEqualTo(200);
            assertThat(connections)
                    .as("Clients using the same (default) mode share connections")
                    .hasSize(1);
            assertThat(get(classical, url)).isEqualTo(200);
            assertThat(connections)
                    .as("A client using a different mode must not reuse a pooled connection")
                    .hasSize(2);
        } finally {
            server.stop();
        }
    }

    @Test
    void create_strictPq_failsWithoutJdkSupport() throws NoSuchAlgorithmException {
        assumeNamedGroupsSupported();
        String[] defaults = getNamedGroups(SSLContext.getDefault().getDefaultSSLParameters());
        assumeThat(defaults).noneSatisfy(group -> assertThat(group).isEqualToIgnoringCase(HYBRID));
        assertThatThrownBy(
                        () -> client(createTestConfig("https://localhost"), Optional.of(TlsKeyExchangeMode.STRICT_PQ)))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ");
    }

    private static List<TlsVersion> tlsVersions(TlsKeyExchangeMode mode) {
        ConnectionSpec spec = OkHttpClients.createConnectionSpecs(mode).get(0);
        return spec.tlsVersions();
    }

    private OkHttpClient client(ClientConfiguration config, Optional<TlsKeyExchangeMode> mode) {
        return OkHttpClients.create(
                ClientConfiguration.builder()
                        .from(config)
                        .tlsKeyExchangeMode(mode)
                        .maxNumRetries(0)
                        .connectTimeout(Duration.ofSeconds(5))
                        .readTimeout(Duration.ofSeconds(5))
                        .build(),
                AGENT,
                hostEventsSink,
                TlsKeyExchangeTest.class);
    }

    private static int get(OkHttpClient client, String url) throws IOException {
        try (Response response =
                client.newCall(new Request.Builder().url(url).get().build()).execute()) {
            return response.code();
        }
    }

    /** Starts an HTTPS server which records the remote address of each connection it receives. */
    private static Undertow startServer(Set<SocketAddress> connections) {
        Undertow server = Undertow.builder()
                .addHttpsListener(0, "localhost", SslSocketFactories.createSslContext(SERVER_SSL_CONFIG))
                .setHandler(exchange -> connections.add(exchange.getConnection().getPeerAddress()))
                .build();
        server.start();
        return server;
    }

    private static String serverUrl(Undertow server) {
        int port = ((InetSocketAddress) server.getListenerInfo().get(0).getAddress()).getPort();
        return "https://localhost:" + port;
    }

    /** Captures the first TLS record sent by an OkHttp client in the given mode, and parses its extensions. */
    private Map<Integer, ByteBuffer> captureClientHelloExtensions(Optional<TlsKeyExchangeMode> mode) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            // Capture the first TLS record from the client, and hang up on it and any retries without responding.
            CompletableFuture<byte[]> clientHello = new CompletableFuture<>();
            executor.execute(() -> {
                while (!server.isClosed()) {
                    try (Socket accepted = server.accept()) {
                        DataInputStream in = new DataInputStream(accepted.getInputStream());
                        byte[] header = new byte[5];
                        in.readFully(header);
                        byte[] record = new byte[((header[3] & 0xFF) << 8) | (header[4] & 0xFF)];
                        in.readFully(record);
                        clientHello.complete(record);
                    } catch (IOException | RuntimeException e) {
                        clientHello.completeExceptionally(e);
                    }
                }
            });

            OkHttpClient client = client(createTestConfig("https://localhost:" + server.getLocalPort()), mode);
            assertThatThrownBy(() -> get(client, "https://localhost:" + server.getLocalPort()))
                    .isInstanceOf(IOException.class);

            return clientHelloExtensions(clientHello.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    /** Parses a ClientHello handshake message into its extensions, keyed by extension type. */
    private static Map<Integer, ByteBuffer> clientHelloExtensions(byte[] handshake) {
        ByteBuffer buffer = ByteBuffer.wrap(handshake);
        assertThat(buffer.get()).as("handshake type").isEqualTo((byte) 1);
        skip(buffer, 3); // handshake length
        skip(buffer, 2 + 32); // legacy_version, random
        skip(buffer, buffer.get() & 0xFF); // legacy_session_id
        skip(buffer, buffer.getShort() & 0xFFFF); // cipher_suites
        skip(buffer, buffer.get() & 0xFF); // legacy_compression_methods
        ByteBuffer extensions = slice(buffer, buffer.getShort() & 0xFFFF);
        Map<Integer, ByteBuffer> result = new HashMap<>();
        while (extensions.hasRemaining()) {
            int type = extensions.getShort() & 0xFFFF;
            result.put(type, slice(extensions, extensions.getShort() & 0xFFFF));
        }
        return result;
    }

    private static List<Integer> supportedGroups(ByteBuffer extension) {
        return uint16List(slice(extension, extension.getShort() & 0xFFFF));
    }

    private static List<Integer> supportedVersions(ByteBuffer extension) {
        return uint16List(slice(extension, extension.get() & 0xFF));
    }

    private static List<Integer> keyShareGroups(ByteBuffer extension) {
        ByteBuffer shares = slice(extension, extension.getShort() & 0xFFFF);
        List<Integer> result = new ArrayList<>();
        while (shares.hasRemaining()) {
            result.add(shares.getShort() & 0xFFFF);
            skip(shares, shares.getShort() & 0xFFFF); // key_exchange
        }
        return result;
    }

    private static List<Integer> uint16List(ByteBuffer buffer) {
        List<Integer> result = new ArrayList<>();
        while (buffer.hasRemaining()) {
            result.add(buffer.getShort() & 0xFFFF);
        }
        return result;
    }

    private static ByteBuffer slice(ByteBuffer buffer, int length) {
        ByteBuffer slice = buffer.slice();
        slice.limit(length);
        skip(buffer, length);
        return slice;
    }

    private static void skip(ByteBuffer buffer, int length) {
        buffer.position(buffer.position() + length);
    }

    /** Skips the current test unless the JVM's default named groups include the hybrid group (JEP 527). */
    private static void assumeHybridGroupEnabledByDefault() {
        assumeNamedGroupsSupported();
        try {
            String[] defaults = getNamedGroups(SSLContext.getDefault().getDefaultSSLParameters());
            assumeThat(defaults)
                    .isNotNull()
                    .anySatisfy(group -> assertThat(group).isEqualToIgnoringCase(HYBRID));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Skips the current test on runtimes without {@code SSLParameters#getNamedGroups}, which was added in JDK 20. */
    private static void assumeNamedGroupsSupported() {
        assumeThat(Arrays.stream(SSLParameters.class.getMethods()).map(Method::getName))
                .contains("getNamedGroups", "setNamedGroups");
    }

    // SSLParameters#getNamedGroups and #setNamedGroups were added in JDK 20, but tests compile against release 17.
    @Nullable
    private static String[] getNamedGroups(SSLParameters parameters) {
        return (String[]) invoke(parameters, "getNamedGroups", new Class<?>[0]);
    }

    private static void setNamedGroups(SSLParameters parameters, String[] namedGroups) {
        invoke(parameters, "setNamedGroups", new Class<?>[] {String[].class}, (Object) namedGroups);
    }

    @Nullable
    private static Object invoke(SSLParameters parameters, String name, Class<?>[] types, Object... args) {
        try {
            return SSLParameters.class.getMethod(name, types).invoke(parameters, args);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns sockets whose named groups are preconfigured, as if set by {@code jdk.tls.namedGroups}. */
    private static final class NamedGroupsSocketFactory extends ForwardingSslSocketFactory {
        private final SSLSocketFactory delegate;
        private final String[] namedGroups;

        NamedGroupsSocketFactory(SSLSocketFactory delegate, String[] namedGroups) {
            this.delegate = delegate;
            this.namedGroups = namedGroups;
        }

        @Override
        SSLSocketFactory getDelegate() {
            return delegate;
        }

        @Override
        Socket wrap(Socket socket) {
            SSLSocket sslSocket = (SSLSocket) socket;
            SSLParameters parameters = sslSocket.getSSLParameters();
            setNamedGroups(parameters, namedGroups);
            sslSocket.setSSLParameters(parameters);
            return sslSocket;
        }
    }
}
