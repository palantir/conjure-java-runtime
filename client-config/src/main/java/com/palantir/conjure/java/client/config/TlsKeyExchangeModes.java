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
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;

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
 * JEP 527 delivers three TLS 1.3 key exchange schemes that combine ML-KEM with traditional ECDHE. This was delivered
 * in JDK 27, and backported to JDK 25, where {@code X25519MLKEM768} is the most preferred named group by default (the
 * other two hybrid schemes use different curves, and are not enabled by default).
 * <p>
 * See:
 * <ul>
 *     <li><a href="https://bugs.openjdk.org/browse/JDK-8314323">JDK-8314323</a></li>
 *     <li><a href="https://github.com/openjdk/jdk25u/commit/83e90e7d76e9ca804384d47a4d529e91f79d8981">jdk25u commit 83e90e7d76</a></li>
 * </ul>
 * <p>
 * The hybrid key share makes the ClientHello large enough that some TLS implementations, and middleboxes, which
 * expect it to arrive in a single TCP read fail the handshake (see <a href="https://tldr.fail">tldr.fail</a>). Each
 * {@link TlsKeyExchangeMode} trades off post-quantum protection against compatibility with such implementations:
 * <ul>
 *     <li>{@link TlsKeyExchangeMode#PREFER_PQ} (the default) offers {@code X25519MLKEM768} first and {@code x25519}
 *     second, followed by the JVM's other configured named groups, even if the JVM's configuration (the JDK defaults,
 *     or the {@code jdk.tls.namedGroups} system property) orders them differently or excludes them. Key shares are
 *     sent for both, so servers without post-quantum support negotiate classical key exchange without an extra round
 *     trip. TLS 1.2 remains enabled. JDKs without the hybrid groups ignore {@code X25519MLKEM768}, so this behaves
 *     like a classical client that prefers {@code x25519}.</li>
 *     <li>{@link TlsKeyExchangeMode#STRICT_PQ} enables only TLS 1.3 and offers only {@code X25519MLKEM768}, followed
 *     by any other hybrid groups the JVM is configured with, so handshakes with servers that support none of them
 *     fail. Like {@link TlsKeyExchangeMode#PREFER_PQ}, this offers {@code X25519MLKEM768} even if the JVM's
 *     configuration excludes it. Building a client in this mode fails if the JDK does not implement
 *     {@code X25519MLKEM768}.</li>
 *     <li>{@link TlsKeyExchangeMode#CLASSICAL} removes the hybrid groups from the JVM's configured named groups, so
 *     the ClientHello neither advertises them nor carries their key shares. Handshakes with servers that only accept
 *     a hybrid group fail.</li>
 * </ul>
 * <p>
 * Clients never fall back from one mode to another automatically. TLS 1.3 authenticates the whole handshake
 * transcript, so an attacker cannot downgrade a {@link TlsKeyExchangeMode#PREFER_PQ} connection to classical key
 * exchange with a server that supports a hybrid group.
 * <p>
 * Because assigning named groups to an {@link SSLParameters} is only supported on JDK 20 and above, this
 * implementation uses reflection. On JDK 19 or below, which predate the hybrid groups,
 * {@link TlsKeyExchangeMode#PREFER_PQ} and {@link TlsKeyExchangeMode#CLASSICAL} leave the JVM's named groups
 * unchanged, and {@link TlsKeyExchangeMode#STRICT_PQ} cannot be used. The same applies to TLS providers whose
 * {@link SSLParameters} do not report the named groups they use.
 */
public final class TlsKeyExchangeModes {

    private static final SafeLogger log = SafeLoggerFactory.get(TlsKeyExchangeModes.class);

    @VisibleForTesting
    static final String X25519MLKEM768 = "X25519MLKEM768";

    @VisibleForTesting
    static final String X25519 = "x25519";

    /** The hybrid post-quantum named groups added by JEP 527. */
    @VisibleForTesting
    static final ImmutableList<String> HYBRID_PQ_NAMED_GROUPS =
            ImmutableList.of(X25519MLKEM768, "SecP256r1MLKEM768", "SecP384r1MLKEM1024");

    /**
     * The mode used by clients whose {@link ClientConfiguration#tlsKeyExchangeMode()} is absent. This is the only
     * place the default is defined.
     */
    @VisibleForTesting
    static final TlsKeyExchangeMode DEFAULT_MODE = TlsKeyExchangeMode.PREFER_PQ;

    private static final String TLS_V1_3 = "TLSv1.3";

    // Only log the lack of post-quantum support once, rather than for every client.
    private static final AtomicBoolean LOGGED_PREFER_PQ_UNAVAILABLE = new AtomicBoolean();

    // SSLParameters#getNamedGroups and #setNamedGroups were added in JDK 20, but we compile against release 17.
    @Nullable
    private static final MethodHandle GET_NAMED_GROUPS =
            findSslParametersMethod("getNamedGroups", MethodType.methodType(String[].class));

    @Nullable
    private static final MethodHandle SET_NAMED_GROUPS =
            findSslParametersMethod("setNamedGroups", MethodType.methodType(void.class, String[].class));

    private TlsKeyExchangeModes() {}

    /** Returns the mode configured for the given client, or the default mode if none is configured. */
    public static TlsKeyExchangeMode mode(ClientConfiguration conf) {
        return conf.tlsKeyExchangeMode().orElse(DEFAULT_MODE);
    }

    /**
     * Returns the TLS protocols to enable in the given mode: {@code supportedProtocols} restricted to TLS 1.3 for
     * {@link TlsKeyExchangeMode#STRICT_PQ}, since the hybrid groups are only defined for TLS 1.3, and unchanged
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
     * @param clientName identifies the client being built in exception and log messages, and must be safe to log
     * @throws SafeIllegalStateException if the mode cannot be used on this JDK
     */
    public static void checkSupported(TlsKeyExchangeMode mode, String clientName) {
        checkSupported(mode, clientName, TlsNamedGroupProbe.isX25519MlKem768Supported());
    }

    @VisibleForTesting
    static void checkSupported(TlsKeyExchangeMode mode, String clientName, boolean jdkSupportsX25519MlKem768) {
        Preconditions.checkNotNull(mode, "mode is required");
        if (jdkSupportsX25519MlKem768) {
            return;
        }
        switch (mode) {
            case STRICT_PQ ->
                throw new SafeIllegalStateException(
                        "TLS key exchange mode STRICT_PQ requires the post-quantum hybrid named group X25519MLKEM768,"
                            + " which this JDK does not implement. This requires a JDK with JEP 527 (JDK 25 with the"
                            + " backport, or JDK 27+), and the group must not be disabled by"
                            + " jdk.tls.disabledAlgorithms.",
                        SafeArg.of("client", clientName),
                        SafeArg.of("javaVersion", Runtime.version().toString()));
            case PREFER_PQ -> {
                if (log.isInfoEnabled() && LOGGED_PREFER_PQ_UNAVAILABLE.compareAndSet(false, true)) {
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
     * Configures the named groups of {@code sslParameters} for the given mode. The parameters are expected to have
     * been read from a new client socket or engine, and so to hold the JVM's configured named groups; the caller must
     * assign them back to the socket or engine before the handshake begins.
     *
     * @throws SSLHandshakeException if {@link TlsKeyExchangeMode#STRICT_PQ} is requested on a runtime that cannot
     *     set named groups, which {@link #checkSupported} detects when the client is built so is not expected, or if
     *     {@link TlsKeyExchangeMode#CLASSICAL} is requested but only hybrid groups are configured
     */
    public static void apply(SSLParameters sslParameters, TlsKeyExchangeMode mode) throws SSLHandshakeException {
        Preconditions.checkNotNull(sslParameters, "sslParameters is required");
        Preconditions.checkNotNull(mode, "mode is required");
        switch (mode) {
            case PREFER_PQ -> applyPreferPq(sslParameters);
            case STRICT_PQ -> applyStrict(sslParameters);
            case CLASSICAL -> applyClassical(sslParameters);
        }
    }

    private static void applyPreferPq(SSLParameters sslParameters) {
        String[] namedGroups = getNamedGroups(sslParameters);
        // Null means the runtime predates JDK 20, or the provider uses defaults we cannot inspect.
        if (namedGroups == null) {
            return;
        }
        String[] preferred = preferPqNamedGroups(namedGroups);
        if (!Arrays.equals(preferred, namedGroups)) {
            setNamedGroups(sslParameters, preferred);
        }
    }

    /**
     * Returns {@code X25519MLKEM768} and {@code x25519}, followed by the remaining {@code namedGroups} in their
     * original order. Both groups are added even if absent from {@code namedGroups}: JSSE ignores named groups the
     * JDK does not implement, so on JDKs without JEP 527 {@code X25519MLKEM768} has no effect.
     */
    @VisibleForTesting
    static String[] preferPqNamedGroups(String[] namedGroups) {
        return Stream.concat(
                        Stream.of(X25519MLKEM768, X25519),
                        Arrays.stream(namedGroups)
                                .filter(group ->
                                        !group.equalsIgnoreCase(X25519MLKEM768) && !group.equalsIgnoreCase(X25519)))
                .toArray(String[]::new);
    }

    private static void applyStrict(SSLParameters sslParameters) throws SSLHandshakeException {
        if (SET_NAMED_GROUPS == null) {
            // Thrown before the handshake begins, so nothing is sent to the server.
            throw new SSLHandshakeException(
                    "TLS key exchange mode STRICT_PQ requires JDK 20 or later to configure TLS named groups");
        }
        String[] namedGroups = getNamedGroups(sslParameters);
        String[] strictGroups = strictPqNamedGroups(namedGroups == null ? new String[0] : namedGroups);
        if (!Arrays.equals(strictGroups, namedGroups)) {
            setNamedGroups(sslParameters, strictGroups);
        }
    }

    /**
     * Returns {@code X25519MLKEM768}, followed by the other hybrid post-quantum groups in {@code namedGroups} in their
     * original order. {@code X25519MLKEM768} is added even if absent from {@code namedGroups}.
     */
    @VisibleForTesting
    static String[] strictPqNamedGroups(String[] namedGroups) {
        return Stream.concat(
                        Stream.of(X25519MLKEM768),
                        Arrays.stream(namedGroups)
                                .filter(TlsKeyExchangeModes::isHybridGroup)
                                .filter(group -> !group.equalsIgnoreCase(X25519MLKEM768)))
                .toArray(String[]::new);
    }

    private static void applyClassical(SSLParameters sslParameters) throws SSLHandshakeException {
        String[] namedGroups = getNamedGroups(sslParameters);
        // Null means the runtime predates JDK 20, or the provider uses defaults we cannot inspect.
        if (namedGroups == null) {
            return;
        }
        String[] classicalGroups = classicalNamedGroups(namedGroups);
        if (classicalGroups.length == 0) {
            // Thrown before the handshake begins, so nothing is sent to the server.
            throw new SSLHandshakeException("TLS key exchange mode CLASSICAL requires a classical named group, but"
                    + " only hybrid post-quantum groups are enabled");
        }
        if (classicalGroups.length != namedGroups.length) {
            setNamedGroups(sslParameters, classicalGroups);
        }
    }

    /** Returns {@code namedGroups} without the hybrid post-quantum groups, keeping the order of the others. */
    @VisibleForTesting
    static String[] classicalNamedGroups(String[] namedGroups) {
        return Arrays.stream(namedGroups).filter(group -> !isHybridGroup(group)).toArray(String[]::new);
    }

    @VisibleForTesting
    static boolean isHybridGroup(String namedGroup) {
        // JSSE matches named group names case-insensitively.
        for (String hybridGroup : HYBRID_PQ_NAMED_GROUPS) {
            if (hybridGroup.equalsIgnoreCase(namedGroup)) {
                return true;
            }
        }
        return false;
    }

    static boolean canSetNamedGroups() {
        return SET_NAMED_GROUPS != null;
    }

    /** Invokes {@code SSLParameters#getNamedGroups}, returning null if the runtime does not support it. */
    @Nullable
    @VisibleForTesting
    static String[] getNamedGroups(SSLParameters sslParameters) {
        if (GET_NAMED_GROUPS == null) {
            return null;
        }
        try {
            return (String[]) GET_NAMED_GROUPS.invokeExact(sslParameters);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            // getNamedGroups does not declare checked exceptions.
            throw new SafeIllegalStateException("Failed to read TLS named groups", t);
        }
    }

    /** Invokes {@code SSLParameters#setNamedGroups}. Only call when {@link #getNamedGroups} returned non-null. */
    @VisibleForTesting
    static void setNamedGroups(SSLParameters sslParameters, String[] namedGroups) {
        Preconditions.checkState(SET_NAMED_GROUPS != null, "SSLParameters#setNamedGroups is unavailable");
        try {
            SET_NAMED_GROUPS.invokeExact(sslParameters, namedGroups);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            // setNamedGroups does not declare checked exceptions.
            throw new SafeIllegalStateException("Failed to configure TLS named groups", t);
        }
    }

    @Nullable
    private static MethodHandle findSslParametersMethod(String name, MethodType type) {
        try {
            return MethodHandles.publicLookup().findVirtual(SSLParameters.class, name, type);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            log.debug(
                    "SSLParameters method is unavailable, TLS named groups will not be modified",
                    SafeArg.of("method", name),
                    e);
            return null;
        }
    }
}
