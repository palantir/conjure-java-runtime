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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLEngineResult.Status;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class TlsNamedGroupProbeTest {

    private static final int X25519_ID = 0x001D;

    /** The test JVM doesn't set jdk.tls.namedGroups, so its defaults include the hybrid group iff the JDK has it. */
    @Test
    void isX25519MlKem768Supported_matchesJvmDefaults() throws NoSuchAlgorithmException {
        String[] defaults =
                SslParametersNamedGroups.getNamedGroups(SSLContext.getDefault().getDefaultSSLParameters());
        boolean enabledByDefault = defaults != null
                && Arrays.stream(defaults)
                        .anyMatch(group -> group.equalsIgnoreCase(TlsKeyExchangeModes.X25519MLKEM768));
        assertThat(TlsNamedGroupProbe.isX25519MlKem768Supported(null)).isEqualTo(enabledByDefault);
        assertThat(TlsNamedGroupProbe.isX25519MlKem768Supported(
                        SSLContext.getDefault().getProvider()))
                .isEqualTo(enabledByDefault);
    }

    @Test
    void isSupported_x25519SupportedOnJdk20Plus() throws NoSuchAlgorithmException {
        assumeThat(SslParametersNamedGroups.canSetNamedGroups()).isTrue();
        assertThat(TlsNamedGroupProbe.isSupported(TlsKeyExchangeModes.X25519, X25519_ID, null))
                .isTrue();
        assertThat(TlsNamedGroupProbe.isSupported(
                        TlsKeyExchangeModes.X25519,
                        X25519_ID,
                        SSLContext.getDefault().getProvider()))
                .isTrue();
    }

    @Test
    void isSupported_unknownGroupReturnsFalse() {
        assertThat(TlsNamedGroupProbe.isSupported("NonExistentNamedGroup", 0xFFFF, null))
                .isFalse();
    }

    @Test
    void isSupported_withUnsupportedProvider_returnsFalseAndMemoizes() {
        AtomicInteger lookups = new AtomicInteger();
        Provider emptyProvider = new Provider("TestEmptyProvider", "1.0", "Empty provider for testing") {
            @Override
            public synchronized Service getService(String type, String algorithm) {
                lookups.incrementAndGet();
                return super.getService(type, algorithm);
            }
        };
        assertThat(TlsNamedGroupProbe.isX25519MlKem768Supported(emptyProvider)).isFalse();
        int afterFirstCall = lookups.get();
        if (SslParametersNamedGroups.canSetNamedGroups()) {
            assertThat(afterFirstCall).isPositive();
        }
        assertThat(TlsNamedGroupProbe.isX25519MlKem768Supported(emptyProvider)).isFalse();
        assertThat(lookups.get()).isEqualTo(afterFirstCall);
    }

    @Test
    void isDefaultProviderSocketFactory_distinguishesDefaultAndCustom() throws NoSuchAlgorithmException {
        assertThat(TlsNamedGroupProbe.isDefaultProviderSocketFactory(
                        SSLContext.getDefault().getSocketFactory()))
                .isTrue();
        assertThat(TlsNamedGroupProbe.isDefaultProviderSocketFactory(mock(SSLSocketFactory.class)))
                .isFalse();
    }

    @Test
    void offersNamedGroup_falseForTruncatedOrUnexpectedRecords() {
        assertThat(TlsNamedGroupProbe.offersNamedGroup(ByteBuffer.allocate(0), TlsNamedGroupProbe.X25519MLKEM768_ID))
                .isFalse();
        // A handshake record header, truncated before the ClientHello.
        assertThat(TlsNamedGroupProbe.offersNamedGroup(
                        ByteBuffer.wrap(new byte[] {22, 3, 1, 0, 10, 1}), TlsNamedGroupProbe.X25519MLKEM768_ID))
                .isFalse();
        // An alert record.
        assertThat(TlsNamedGroupProbe.offersNamedGroup(
                        ByteBuffer.wrap(new byte[] {21, 3, 3, 0, 2, 2, 40}), TlsNamedGroupProbe.X25519MLKEM768_ID))
                .isFalse();
    }

    @ParameterizedTest
    @EnumSource(
            value = Status.class,
            names = {"BUFFER_OVERFLOW", "BUFFER_UNDERFLOW", "CLOSED"})
    void clientHelloOffersNamedGroup_falseWhenWrapFails(Status status) throws SSLException {
        SSLEngine engine = engineReturning(new SSLEngineResult(status, HandshakeStatus.NEED_WRAP, 0, 0));
        assertThat(TlsNamedGroupProbe.clientHelloOffersNamedGroup(
                        engine, TlsKeyExchangeModes.X25519MLKEM768, TlsNamedGroupProbe.X25519MLKEM768_ID))
                .isFalse();
        verify(engine).closeOutbound();
    }

    @Test
    void clientHelloOffersNamedGroup_falseWhenWrapProducesNothing() throws SSLException {
        SSLEngine engine = engineReturning(new SSLEngineResult(Status.OK, HandshakeStatus.NEED_TASK, 0, 0));
        assertThat(TlsNamedGroupProbe.clientHelloOffersNamedGroup(
                        engine, TlsKeyExchangeModes.X25519MLKEM768, TlsNamedGroupProbe.X25519MLKEM768_ID))
                .isFalse();
        verify(engine).closeOutbound();
    }

    private static SSLEngine engineReturning(SSLEngineResult result) throws SSLException {
        SSLSession session = mock(SSLSession.class);
        when(session.getPacketBufferSize()).thenReturn(16709);
        SSLEngine engine = mock(SSLEngine.class);
        when(engine.getSession()).thenReturn(session);
        when(engine.wrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenReturn(result);
        return engine;
    }
}
