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

package com.palantir.conjure.java.client.config;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.MapMaker;
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.security.Provider;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;

/**
 * Applies a {@link TlsKeyExchangeMode} to the TLS connections made by clients, so that every client implementation
 * interprets a configured mode the same way. Client implementations are expected to:
 * <ol>
 *     <li>resolve the mode with {@link #mode(ClientConfiguration)}, which defines the default used when none is
 *     configured,</li>
 *     <li>call {@link #checkSupported(TlsKeyExchangeMode, String)} when building a client,</li>
 *     <li>restrict the TLS protocols they enable with {@link #supportedProtocols(String[], TlsKeyExchangeMode)},
 *     and</li>
 *     <li>call {@link #apply(SSLParameters, TlsKeyExchangeMode)} with the parameters of each new socket before its
 *     handshake begins.</li>
 * </ol>
 * <p>
 * Each {@link TlsKeyExchangeMode} maps to an explicit allowlist of TLS named groups, applied regardless of the JVM's
 * default named groups or {@code jdk.tls.namedGroups} system property (JSSE silently ignores named groups that the
 * runtime does not implement):
 * <ul>
 *     <li>{@link TlsKeyExchangeMode#PREFER_PQ} (the default) offers post-quantum groups ({@code X25519MLKEM768}
 *     most preferred) followed by classical groups ({@code x25519} most preferred). On JDKs with JEP 527, JSSE sends
 *     key shares for both {@code X25519MLKEM768} and {@code x25519}, so servers without post-quantum support
 *     negotiate classical key exchange without an extra round trip. TLS 1.2 remains enabled.</li>
 *     <li>{@link TlsKeyExchangeMode#STRICT_PQ} enables only TLS 1.3 and offers only post-quantum groups
 *     ({@code X25519MLKEM768} most preferred), so handshakes with servers that do not support post-quantum key
 *     exchange fail. Building a client in this mode fails if the JDK does not implement {@code X25519MLKEM768}.</li>
 *     <li>{@link TlsKeyExchangeMode#CLASSICAL} offers only classical groups ({@code x25519} most preferred) and no
 *     post-quantum groups, avoiding the larger ClientHello messages that broken middleboxes mishandle (see
 *     <a href="https://tldr.fail">tldr.fail</a>). Handshakes with servers that require post-quantum key exchange
 *     fail.</li>
 * </ul>
 * <p>
 * Because assigning named groups to an {@link SSLParameters} is only supported on JDK 20 and above, this
 * implementation uses reflection. On JDK 19 or below, which predate the post-quantum groups,
 * {@link TlsKeyExchangeMode#PREFER_PQ} and {@link TlsKeyExchangeMode#CLASSICAL} leave the JVM's named groups
 * unchanged, and {@link TlsKeyExchangeMode#STRICT_PQ} fails closed.
 */
public final class TlsKeyExchangeModes {

    private static final SafeLogger log = SafeLoggerFactory.get(TlsKeyExchangeModes.class);

    @VisibleForTesting
    static final String X25519MLKEM768 = "X25519MLKEM768";

    @VisibleForTesting
    static final String X25519 = "x25519";

    /** Approved post-quantum TLS 1.3 named groups (hybrid and pure ML-KEM), in preference order. */
    @VisibleForTesting
    static final ImmutableList<String> PQ_NAMED_GROUPS =
            ImmutableList.of(X25519MLKEM768, "SecP384r1MLKEM1024", "SecP256r1MLKEM768", "MLKEM1024", "MLKEM768");

    /**
     * Approved classical TLS named groups, in preference order. Intentionally narrower than the JDK defaults (excludes
     * {@code secp521r1}, {@code x448}, and {@code ffdhe*}) to keep a consistent cross-language allowlist.
     */
    @VisibleForTesting
    static final ImmutableList<String> CLASSICAL_NAMED_GROUPS = ImmutableList.of(X25519, "secp384r1", "secp256r1");

    @VisibleForTesting
    static final ImmutableList<String> PREFER_PQ_NAMED_GROUPS = ImmutableList.<String>builder()
            .addAll(PQ_NAMED_GROUPS)
            .addAll(CLASSICAL_NAMED_GROUPS)
            .build();

    /**
     * The mode used by clients whose {@link ClientConfiguration#tlsKeyExchangeMode()} is absent. This is the only
     * place the default is defined.
     */
    @VisibleForTesting
    static final TlsKeyExchangeMode DEFAULT_MODE = TlsKeyExchangeMode.PREFER_PQ;

    private static final String TLS_V1_3 = "TLSv1.3";

    // Only log the lack of post-quantum support once, rather than for every client.
    private static final AtomicBoolean LOGGED_PREFER_PQ_UNAVAILABLE = new AtomicBoolean();

    private static final Set<Provider> LOGGED_PROVIDER_PREFER_PQ_UNAVAILABLE =
            Collections.newSetFromMap(new MapMaker().weakKeys().makeMap());

    private TlsKeyExchangeModes() {}

    /** Returns the mode configured for the given client, or the default mode if none is configured. */
    public static TlsKeyExchangeMode mode(ClientConfiguration conf) {
        return conf.tlsKeyExchangeMode().orElse(DEFAULT_MODE);
    }

    /**
     * Returns the TLS protocols to enable in the given mode: {@code supportedProtocols} restricted to TLS 1.3 for
     * {@link TlsKeyExchangeMode#STRICT_PQ}, since post-quantum groups are only defined for TLS 1.3, and unchanged
     * otherwise.
     *
     * @throws com.palantir.logsafe.exceptions.SafeIllegalArgumentException if {@link TlsKeyExchangeMode#STRICT_PQ}
     *     is requested but {@code supportedProtocols} does not include TLS 1.3
     */
    public static String[] supportedProtocols(String[] supportedProtocols, TlsKeyExchangeMode mode) {
        Preconditions.checkNotNull(supportedProtocols, "supportedProtocols is required");
        Preconditions.checkNotNull(mode, "mode is required");
        if (mode != TlsKeyExchangeMode.STRICT_PQ) {
            return supportedProtocols;
        }
        String[] protocols =
                Arrays.stream(supportedProtocols).filter(TLS_V1_3::equals).toArray(String[]::new);
        Preconditions.checkArgument(
                protocols.length > 0,
                "TLS key exchange mode STRICT_PQ requires TLSv1.3",
                SafeArg.of("supportedProtocols", Arrays.asList(supportedProtocols)));
        return protocols;
    }

    /**
     * Checks, when a client is built, that the given mode can be used. Throws if {@link TlsKeyExchangeMode#STRICT_PQ}
     * is requested but the JDK does not implement {@code X25519MLKEM768}, and logs (once per JVM) if
     * {@link TlsKeyExchangeMode#PREFER_PQ} is used on such a JDK.
     *
     * @param mode the TLS key exchange mode configured for the client
     * @param clientName identifies the client being built in exception and log messages, and must be safe to log
     * @throws SafeIllegalStateException if the mode cannot be used on this JDK
     */
    public static void checkSupported(TlsKeyExchangeMode mode, @Safe String clientName) {
        checkSupported(mode, clientName, TlsNamedGroupProbe.isX25519MlKem768Supported(null), null);
    }

    /**
     * Checks, when a client is built, that the given mode can be used with {@code socketFactory}. If
     * {@code socketFactory} belongs to the JVM's default TLS provider, probes the default provider; otherwise
     * ({@code socketFactory} comes from an unregistered provider or custom wrapper), skips the default-provider probe
     * to avoid false rejections or misleading logs (the mode is still applied via {@link #apply} and enforced at
     * handshake time).
     *
     * @param mode the TLS key exchange mode configured for the client
     * @param clientName identifies the client being built in exception and log messages, and must be safe to log
     * @param socketFactory the socket factory used by the client
     * @throws SafeIllegalStateException if {@link TlsKeyExchangeMode#STRICT_PQ} is requested, {@code socketFactory}
     *     belongs to the default provider, and that provider does not implement {@code X25519MLKEM768}
     */
    public static void checkSupported(
            TlsKeyExchangeMode mode, @Safe String clientName, SSLSocketFactory socketFactory) {
        Preconditions.checkNotNull(mode, "mode is required");
        Preconditions.checkNotNull(socketFactory, "socketFactory is required");
        if (!TlsNamedGroupProbe.isDefaultProviderSocketFactory(socketFactory)) {
            return;
        }
        checkSupported(mode, clientName, TlsNamedGroupProbe.isX25519MlKem768Supported(null), null);
    }

    /**
     * Checks, when a client is built, that the given mode can be used with {@code securityProvider}, probing that
     * provider directly rather than the JVM's default TLS provider.
     *
     * @param mode the TLS key exchange mode configured for the client
     * @param clientName identifies the client being built in exception and log messages, and must be safe to log
     * @param securityProvider the security provider used to build the client's TLS context
     * @throws SafeIllegalStateException if {@link TlsKeyExchangeMode#STRICT_PQ} is requested and
     *     {@code securityProvider} does not support {@code X25519MLKEM768}
     */
    public static void checkSupported(TlsKeyExchangeMode mode, @Safe String clientName, Provider securityProvider) {
        Preconditions.checkNotNull(mode, "mode is required");
        Preconditions.checkNotNull(securityProvider, "securityProvider is required");
        checkSupported(
                mode, clientName, TlsNamedGroupProbe.isX25519MlKem768Supported(securityProvider), securityProvider);
    }

    @VisibleForTesting
    static void checkSupported(
            TlsKeyExchangeMode mode, @Safe String clientName, boolean providerSupportsX25519MlKem768) {
        checkSupported(mode, clientName, providerSupportsX25519MlKem768, null);
    }

    private static void checkSupported(
            TlsKeyExchangeMode mode,
            @Safe String clientName,
            boolean providerSupportsX25519MlKem768,
            @Nullable Provider securityProvider) {
        Preconditions.checkNotNull(mode, "mode is required");
        if (providerSupportsX25519MlKem768) {
            return;
        }
        switch (mode) {
            case STRICT_PQ -> {
                if (securityProvider != null) {
                    throw new SafeIllegalStateException(
                            "TLS key exchange mode STRICT_PQ requires the post-quantum hybrid named group"
                                    + " X25519MLKEM768, which the configured security provider does not support.",
                            SafeArg.of("client", clientName),
                            SafeArg.of("securityProvider", securityProvider.getName()),
                            SafeArg.of("javaVersion", Runtime.version().toString()));
                }
                throw new SafeIllegalStateException(
                        "TLS key exchange mode STRICT_PQ requires the post-quantum hybrid named group X25519MLKEM768,"
                            + " which this JDK does not implement. This requires a JDK with JEP 527 (JDK 25 with the"
                            + " backport, or JDK 27+), and the group must not be disabled by"
                            + " jdk.tls.disabledAlgorithms.",
                        SafeArg.of("client", clientName),
                        SafeArg.of("javaVersion", Runtime.version().toString()));
            }
            case PREFER_PQ -> {
                if (securityProvider != null) {
                    if (log.isInfoEnabled() && LOGGED_PROVIDER_PREFER_PQ_UNAVAILABLE.add(securityProvider)) {
                        log.info(
                                "The configured security provider does not support the post-quantum hybrid named group"
                                        + " X25519MLKEM768, so clients using TLS key exchange mode PREFER_PQ will use"
                                        + " classical key exchange. This is only logged once per provider.",
                                SafeArg.of("client", clientName),
                                SafeArg.of("securityProvider", securityProvider.getName()),
                                SafeArg.of("javaVersion", Runtime.version().toString()));
                    }
                } else if (log.isInfoEnabled() && LOGGED_PREFER_PQ_UNAVAILABLE.compareAndSet(false, true)) {
                    log.info(
                            "This JDK does not implement the post-quantum hybrid named group X25519MLKEM768, so"
                                    + " clients using TLS key exchange mode PREFER_PQ use classical key exchange."
                                    + " Post-quantum key exchange requires a JDK with JEP 527 (JDK 25 with the"
                                    + " backport, or JDK 27+). This is only logged once.",
                            SafeArg.of("client", clientName),
                            SafeArg.of("javaVersion", Runtime.version().toString()));
                }
            }
            case CLASSICAL -> {}
        }
    }

    /**
     * Configures the named groups of {@code sslParameters} to the allowlist for the given mode; the caller must
     * assign the parameters back to the socket or engine before the handshake begins.
     *
     * @throws SSLHandshakeException if {@link TlsKeyExchangeMode#STRICT_PQ} is requested on a runtime that cannot
     *     set named groups (JDK 19 or below), which {@link #checkSupported} also detects when the client is built
     */
    public static void apply(SSLParameters sslParameters, TlsKeyExchangeMode mode) throws SSLHandshakeException {
        Preconditions.checkNotNull(sslParameters, "sslParameters is required");
        Preconditions.checkNotNull(mode, "mode is required");
        if (!SslParametersNamedGroups.canSetNamedGroups()) {
            if (mode == TlsKeyExchangeMode.STRICT_PQ) {
                // Thrown before the handshake begins, so nothing is sent to the server.
                throw new SSLHandshakeException(
                        "TLS key exchange mode STRICT_PQ requires JDK 20 or later to configure TLS named groups");
            }
            return;
        }
        SslParametersNamedGroups.setNamedGroups(sslParameters, namedGroups(mode));
    }

    @VisibleForTesting
    static String[] namedGroups(TlsKeyExchangeMode mode) {
        return switch (mode) {
            case PREFER_PQ -> PREFER_PQ_NAMED_GROUPS.toArray(new String[0]);
            case STRICT_PQ -> PQ_NAMED_GROUPS.toArray(new String[0]);
            case CLASSICAL -> CLASSICAL_NAMED_GROUPS.toArray(new String[0]);
        };
    }
}
