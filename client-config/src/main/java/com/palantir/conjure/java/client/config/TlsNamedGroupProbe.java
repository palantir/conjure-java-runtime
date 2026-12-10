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
import com.google.common.base.Suppliers;
import com.google.common.collect.MapMaker;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.Provider;
import java.util.Optional;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * Probes whether a TLS provider (the JVM's default provider or an explicitly supplied {@link Provider}) actually
 * advertises a given TLS 1.3 named group in a ClientHello.
 * <p>
 * Note that the "default" TLS provider here refers to whichever provider is in slot one (e.g.
 * {@code security.provider.1}); by default, this is SunJSSE, but may be a different implementation.
 * <p>
 * JSSE has no {@code getSupportedNamedGroups} API: {@code SSLParameters#getNamedGroups()} is filtered by
 * {@code jdk.tls.namedGroups} and does not reflect {@code jdk.tls.disabledAlgorithms}, while
 * {@code setNamedGroups} silently ignores unimplemented names. Generating a ClientHello with an {@link SSLEngine}
 * and checking its {@code supported_groups} extension reliably determines runtime support.
 */
final class TlsNamedGroupProbe {

    private static final SafeLogger log = SafeLoggerFactory.get(TlsNamedGroupProbe.class);

    private static final String TLS = "TLS";
    private static final String TLS_V1_3 = "TLSv1.3";

    // IANA TLS registry values.
    private static final int HANDSHAKE_CONTENT_TYPE = 22;
    private static final int CLIENT_HELLO_HANDSHAKE_TYPE = 1;
    private static final int SUPPORTED_GROUPS_EXTENSION = 10;

    private static final String X25519MLKEM768 = "X25519MLKEM768";

    @VisibleForTesting
    static final int X25519MLKEM768_ID = 0x11EC;

    // Whether the JDK implements X25519MLKEM768 does not change, so is only determined once.
    private static final Supplier<Boolean> SUPPORTS_X25519MLKEM768 =
            Suppliers.memoize(() -> isSupported(X25519MLKEM768, X25519MLKEM768_ID, null));

    // Weak keys use identity equality (avoiding Provider's Hashtable#equals) and allow GC of short-lived providers.
    private static final ConcurrentMap<Provider, Boolean> PROVIDER_SUPPORTS_X25519MLKEM768 =
            new MapMaker().weakKeys().makeMap();

    private static final Supplier<Optional<Class<? extends SSLSocketFactory>>> DEFAULT_SOCKET_FACTORY_CLASS =
            Suppliers.memoize(TlsNamedGroupProbe::probeDefaultSocketFactoryClass);

    private TlsNamedGroupProbe() {}

    static boolean isX25519MlKem768Supported(@Nullable Provider provider) {
        if (provider == null) {
            return SUPPORTS_X25519MLKEM768.get();
        }
        return PROVIDER_SUPPORTS_X25519MLKEM768.computeIfAbsent(
                provider, p -> isSupported(X25519MLKEM768, X25519MLKEM768_ID, p));
    }

    /**
     * Returns true if {@code socketFactory} is an instance of the JVM default TLS provider's {@link SSLSocketFactory}.
     */
    static boolean isDefaultProviderSocketFactory(SSLSocketFactory socketFactory) {
        return DEFAULT_SOCKET_FACTORY_CLASS
                .get()
                .map(defaultClass -> defaultClass.equals(socketFactory.getClass()))
                .orElse(false);
    }

    private static Optional<Class<? extends SSLSocketFactory>> probeDefaultSocketFactoryClass() {
        try {
            SSLContext context = SSLContext.getInstance(TLS);
            context.init(null, new TrustManager[0], null);
            return Optional.of(context.getSocketFactory().getClass());
        } catch (GeneralSecurityException | RuntimeException e) {
            log.warn("Unable to determine the default TLS provider's SSLSocketFactory class", e);
            return Optional.empty();
        }
    }

    /**
     * Returns true if {@code provider} (or the JVM's default TLS provider when {@code provider} is null) offers
     * {@code groupName} (with IANA code point {@code ianaGroupId}) when configured as the sole named group on an
     * {@link SSLEngine}.
     */
    @VisibleForTesting
    static boolean isSupported(@Safe String groupName, int ianaGroupId, @Nullable Provider provider) {
        if (!SslParametersNamedGroups.canSetNamedGroups()) {
            return false;
        }
        try {
            SSLContext context =
                    provider == null ? SSLContext.getInstance(TLS_V1_3) : SSLContext.getInstance(TLS, provider);
            // No trust managers are needed to generate a ClientHello.
            context.init(null, new TrustManager[0], null);
            SSLEngine engine = context.createSSLEngine();
            engine.setUseClientMode(true);
            SSLParameters parameters = engine.getSSLParameters();
            parameters.setProtocols(new String[] {TLS_V1_3});
            SslParametersNamedGroups.setNamedGroups(parameters, new String[] {groupName});
            engine.setSSLParameters(parameters);
            return clientHelloOffersNamedGroup(engine, groupName, ianaGroupId);
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            log.warn(
                    "Unable to determine whether the TLS provider implements the TLS named group",
                    SafeArg.of("namedGroup", groupName),
                    SafeArg.of("securityProvider", provider == null ? "default" : provider.getName()),
                    e);
            return false;
        }
    }

    /**
     * Returns true if the ClientHello that {@code engine}, a client-mode engine whose handshake has not begun,
     * produces lists {@code ianaGroupId}. Returns false, logging a warning, if the engine doesn't produce a
     * ClientHello. The engine is closed afterwards.
     */
    @VisibleForTesting
    static boolean clientHelloOffersNamedGroup(SSLEngine engine, @Safe String groupName, int ianaGroupId)
            throws SSLException {
        try {
            // A packet buffer holds the largest possible TLS record, so a single wrap produces the whole ClientHello.
            ByteBuffer clientHello = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
            SSLEngineResult result = engine.wrap(ByteBuffer.allocate(0), clientHello);
            if (result.getStatus() != SSLEngineResult.Status.OK || result.bytesProduced() == 0) {
                // Not expected from the JDK's provider. BUFFER_OVERFLOW or CLOSED leave no ClientHello to inspect.
                log.warn(
                        "Unable to determine whether the JDK implements the TLS named group, because the TLS"
                                + " provider did not produce a ClientHello",
                        SafeArg.of("namedGroup", groupName),
                        SafeArg.of("status", result.getStatus()),
                        SafeArg.of("handshakeStatus", result.getHandshakeStatus()),
                        SafeArg.of("bytesProduced", result.bytesProduced()));
                return false;
            }
            clientHello.flip();
            return offersNamedGroup(clientHello, ianaGroupId);
        } finally {
            engine.closeOutbound();
        }
    }

    /** Returns true if {@code record}, a TLS record holding a ClientHello, lists {@code ianaGroupId}. */
    @VisibleForTesting
    static boolean offersNamedGroup(ByteBuffer record, int ianaGroupId) {
        try {
            if (Byte.toUnsignedInt(record.get()) != HANDSHAKE_CONTENT_TYPE) {
                return false;
            }
            skip(record, 2); // legacy_record_version
            ByteBuffer payload = slice(record, Short.toUnsignedInt(record.getShort()));
            if (Byte.toUnsignedInt(payload.get()) != CLIENT_HELLO_HANDSHAKE_TYPE) {
                return false;
            }
            skip(payload, 3 + 2 + 32); // handshake length, legacy_version, random
            skip(payload, Byte.toUnsignedInt(payload.get())); // legacy_session_id
            skip(payload, Short.toUnsignedInt(payload.getShort())); // cipher_suites
            skip(payload, Byte.toUnsignedInt(payload.get())); // legacy_compression_methods
            ByteBuffer extensions = slice(payload, Short.toUnsignedInt(payload.getShort()));
            while (extensions.hasRemaining()) {
                int type = Short.toUnsignedInt(extensions.getShort());
                ByteBuffer data = slice(extensions, Short.toUnsignedInt(extensions.getShort()));
                if (type == SUPPORTED_GROUPS_EXTENSION) {
                    ByteBuffer groups = slice(data, Short.toUnsignedInt(data.getShort()));
                    while (groups.hasRemaining()) {
                        if (Short.toUnsignedInt(groups.getShort()) == ianaGroupId) {
                            return true;
                        }
                    }
                    return false;
                }
            }
            return false;
        } catch (BufferUnderflowException | IllegalArgumentException e) {
            // Truncated or malformed.
            return false;
        }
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
}
