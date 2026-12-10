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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableList;
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.api.config.ssl.SslConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import java.nio.file.Paths;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class TlsKeyExchangeModesTest {

    @Test
    void namedGroups_preferPq_putsPqBeforeClassical() {
        assertThat(TlsKeyExchangeModes.namedGroups(TlsKeyExchangeMode.PREFER_PQ))
                .containsExactly(
                        "X25519MLKEM768",
                        "SecP384r1MLKEM1024",
                        "SecP256r1MLKEM768",
                        "MLKEM1024",
                        "MLKEM768",
                        "x25519",
                        "secp384r1",
                        "secp256r1");
    }

    @Test
    void namedGroups_strictPq_containsOnlyPqGroups() {
        assertThat(TlsKeyExchangeModes.namedGroups(TlsKeyExchangeMode.STRICT_PQ))
                .containsExactly("X25519MLKEM768", "SecP384r1MLKEM1024", "SecP256r1MLKEM768", "MLKEM1024", "MLKEM768");
    }

    @Test
    void namedGroups_classical_containsOnlyClassicalGroups() {
        assertThat(TlsKeyExchangeModes.namedGroups(TlsKeyExchangeMode.CLASSICAL))
                .containsExactly("x25519", "secp384r1", "secp256r1");
    }

    @ParameterizedTest
    @EnumSource(TlsKeyExchangeMode.class)
    void apply_setsAllowlistRegardlessOfExistingNamedGroups(TlsKeyExchangeMode mode) throws SSLHandshakeException {
        assumeThat(SslParametersNamedGroups.canSetNamedGroups()).isTrue();
        SSLParameters parameters = new SSLParameters();
        SslParametersNamedGroups.setNamedGroups(parameters, new String[] {"ffdhe2048"});
        TlsKeyExchangeModes.apply(parameters, mode);
        assertThat(SslParametersNamedGroups.getNamedGroups(parameters))
                .containsExactly(TlsKeyExchangeModes.namedGroups(mode));
    }

    @ParameterizedTest
    @EnumSource(TlsKeyExchangeMode.class)
    void apply_setsAllowlistWhenNamedGroupsUnset(TlsKeyExchangeMode mode) throws SSLHandshakeException {
        assumeThat(SslParametersNamedGroups.canSetNamedGroups()).isTrue();
        SSLParameters parameters = new SSLParameters();
        TlsKeyExchangeModes.apply(parameters, mode);
        assertThat(SslParametersNamedGroups.getNamedGroups(parameters))
                .containsExactly(TlsKeyExchangeModes.namedGroups(mode));
    }

    @Test
    void apply_strictPq_throwsWhenSetNamedGroupsUnavailable() {
        assumeThat(SslParametersNamedGroups.canSetNamedGroups()).isFalse();
        assertThatThrownBy(() -> TlsKeyExchangeModes.apply(new SSLParameters(), TlsKeyExchangeMode.STRICT_PQ))
                .isInstanceOf(SSLHandshakeException.class)
                .hasMessageContaining("STRICT_PQ");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void apply_otherModes_noOpWhenSetNamedGroupsUnavailable(TlsKeyExchangeMode mode) throws SSLHandshakeException {
        assumeThat(SslParametersNamedGroups.canSetNamedGroups()).isFalse();
        SSLParameters parameters = new SSLParameters();
        TlsKeyExchangeModes.apply(parameters, mode);
        assertThat(SslParametersNamedGroups.getNamedGroups(parameters)).isNull();
    }

    @Test
    void supportedProtocols_strictPq_restrictsToTls13() {
        assertThat(TlsKeyExchangeModes.supportedProtocols(
                        new String[] {"TLSv1.3", "TLSv1.2"}, TlsKeyExchangeMode.STRICT_PQ))
                .containsExactly("TLSv1.3");
    }

    @Test
    void supportedProtocols_strictPq_throwsWithoutTls13() {
        assertThatThrownBy(() ->
                        TlsKeyExchangeModes.supportedProtocols(new String[] {"TLSv1.2"}, TlsKeyExchangeMode.STRICT_PQ))
                .isInstanceOf(SafeIllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void supportedProtocols_otherModes_unchanged(TlsKeyExchangeMode mode) {
        assertThat(TlsKeyExchangeModes.supportedProtocols(new String[] {"TLSv1.3", "TLSv1.2"}, mode))
                .containsExactly("TLSv1.3", "TLSv1.2");
    }

    @Test
    void checkSupported_strictPq_throwsWithoutJdkSupport() {
        assertThatThrownBy(() -> TlsKeyExchangeModes.checkSupported(TlsKeyExchangeMode.STRICT_PQ, "test", false))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void checkSupported_otherModes_allowMissingJdkSupport(TlsKeyExchangeMode mode) {
        TlsKeyExchangeModes.checkSupported(mode, "test", false);
    }

    @ParameterizedTest
    @EnumSource(TlsKeyExchangeMode.class)
    void checkSupported_allModes_acceptJdkSupport(TlsKeyExchangeMode mode) {
        TlsKeyExchangeModes.checkSupported(mode, "test", true);
    }

    @Test
    void checkSupported_customSocketFactory_skipsDefaultProviderProbe() {
        SSLSocketFactory customSocketFactory = mock(SSLSocketFactory.class);
        for (TlsKeyExchangeMode mode : TlsKeyExchangeMode.values()) {
            TlsKeyExchangeModes.checkSupported(mode, "test", customSocketFactory);
        }
    }

    @Test
    void checkSupported_explicitUnsupportedProvider_throwsForStrictPq() {
        Provider emptyProvider = new Provider("TestEmptyProvider", "1.0", "Empty provider for testing") {};
        assertThatThrownBy(
                        () -> TlsKeyExchangeModes.checkSupported(TlsKeyExchangeMode.STRICT_PQ, "test", emptyProvider))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ")
                .hasMessageContaining("TestEmptyProvider");
        TlsKeyExchangeModes.checkSupported(TlsKeyExchangeMode.PREFER_PQ, "test", emptyProvider);
        TlsKeyExchangeModes.checkSupported(TlsKeyExchangeMode.CLASSICAL, "test", emptyProvider);
    }

    @Test
    void checkSupported_defaultSocketFactory_probesDefaultProvider() throws NoSuchAlgorithmException {
        SSLSocketFactory defaultSocketFactory = SSLContext.getDefault().getSocketFactory();
        if (TlsNamedGroupProbe.isX25519MlKem768Supported(null)) {
            TlsKeyExchangeModes.checkSupported(TlsKeyExchangeMode.STRICT_PQ, "test", defaultSocketFactory);
        } else {
            assertThatThrownBy(() -> TlsKeyExchangeModes.checkSupported(
                            TlsKeyExchangeMode.STRICT_PQ, "test", defaultSocketFactory))
                    .isInstanceOf(SafeIllegalStateException.class)
                    .hasMessageContaining("STRICT_PQ");
        }
    }

    @Test
    void mode_defaultsToPreferPq() {
        SslConfiguration sslConfig = SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks"));
        ClientConfiguration conf = ClientConfiguration.builder()
                .from(ClientConfigurations.of(
                        ImmutableList.of("https://localhost"),
                        SslSocketFactories.createSslSocketFactory(sslConfig),
                        SslSocketFactories.createX509TrustManager(sslConfig)))
                .userAgent(UserAgent.of(UserAgent.Agent.of("test", "0.0.1")))
                .build();
        assertThat(conf.tlsKeyExchangeMode()).isEmpty();
        assertThat(TlsKeyExchangeModes.DEFAULT_MODE).isEqualTo(TlsKeyExchangeMode.PREFER_PQ);
        assertThat(TlsKeyExchangeModes.mode(conf)).isEqualTo(TlsKeyExchangeModes.DEFAULT_MODE);
        for (TlsKeyExchangeMode mode : TlsKeyExchangeMode.values()) {
            assertThat(TlsKeyExchangeModes.mode(ClientConfiguration.builder()
                            .from(conf)
                            .tlsKeyExchangeMode(mode)
                            .build()))
                    .isEqualTo(mode);
        }
    }
}
