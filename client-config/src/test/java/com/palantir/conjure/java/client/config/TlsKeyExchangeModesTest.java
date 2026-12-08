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

import com.google.common.collect.ImmutableList;
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.api.config.ssl.SslConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import java.nio.ByteBuffer;
import java.nio.file.Paths;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class TlsKeyExchangeModesTest {

    private static final String HYBRID = TlsKeyExchangeModes.X25519MLKEM768;
    private static final String SECP256R1_MLKEM768 = "SecP256r1MLKEM768";
    private static final int X25519MLKEM768_ID = 0x11EC;

    @Test
    void preferPqNamedGroups_putsHybridThenX25519First() {
        assertThat(TlsKeyExchangeModes.preferPqNamedGroups(new String[] {"secp256r1", "x25519", HYBRID, "x448"}))
                .containsExactly(HYBRID, "x25519", "secp256r1", "x448");
    }

    @Test
    void preferPqNamedGroups_addsMissingGroups() {
        assertThat(TlsKeyExchangeModes.preferPqNamedGroups(new String[] {"secp256r1"}))
                .containsExactly(HYBRID, "x25519", "secp256r1");
        assertThat(TlsKeyExchangeModes.preferPqNamedGroups(new String[0])).containsExactly(HYBRID, "x25519");
    }

    @Test
    void preferPqNamedGroups_keepsOtherHybridGroupsInOrder() {
        assertThat(TlsKeyExchangeModes.preferPqNamedGroups(
                        new String[] {"secp256r1", SECP256R1_MLKEM768, "x25519", HYBRID}))
                .containsExactly(HYBRID, "x25519", "secp256r1", SECP256R1_MLKEM768);
    }

    @Test
    void preferPqNamedGroups_isCaseInsensitive() {
        assertThat(TlsKeyExchangeModes.preferPqNamedGroups(new String[] {"X25519", "x25519mlkem768", "secp256r1"}))
                .containsExactly(HYBRID, "x25519", "secp256r1");
    }

    @Test
    void classicalNamedGroups_removesAllHybridGroups() {
        assertThat(TlsKeyExchangeModes.classicalNamedGroups(
                        new String[] {SECP256R1_MLKEM768, "x25519", "x25519mlkem768", "secp256r1"}))
                .containsExactly("x25519", "secp256r1");
    }

    @Test
    void classicalNamedGroups_noOpWhenAbsent() {
        assertThat(TlsKeyExchangeModes.classicalNamedGroups(new String[] {"x25519", "secp256r1"}))
                .containsExactly("x25519", "secp256r1");
    }

    @Test
    void apply_preferPq_putsHybridThenX25519First() throws SSLHandshakeException {
        SSLParameters parameters = parametersWithNamedGroups("secp256r1", "x25519");
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.PREFER_PQ);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).containsExactly(HYBRID, "x25519", "secp256r1");
    }

    @Test
    void apply_preferPq_leavesUnsetNamedGroupsUnset() throws SSLHandshakeException {
        // Doesn't require JDK 20+: a new SSLParameters has no named groups, and older runtimes also report null.
        SSLParameters parameters = new SSLParameters();
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.PREFER_PQ);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).isNull();
    }

    @Test
    void apply_classical_removesHybridGroups() throws SSLHandshakeException {
        SSLParameters parameters = parametersWithNamedGroups(HYBRID, "x25519", "secp256r1");
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.CLASSICAL);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).containsExactly("x25519", "secp256r1");
    }

    @Test
    void apply_classical_throwsWithOnlyHybridGroups() {
        SSLParameters parameters = parametersWithNamedGroups(HYBRID, SECP256R1_MLKEM768);
        assertThatThrownBy(() -> TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.CLASSICAL))
                .isInstanceOf(SSLHandshakeException.class)
                .hasMessageContaining("CLASSICAL");
    }

    @Test
    void apply_classical_leavesUnsetNamedGroupsUnset() throws SSLHandshakeException {
        SSLParameters parameters = new SSLParameters();
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.CLASSICAL);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).isNull();
    }

    @Test
    void strictPqNamedGroups_putsHybridFirstAndKeepsOtherHybridGroups() {
        assertThat(TlsKeyExchangeModes.strictPqNamedGroups(
                        new String[] {"x25519", SECP256R1_MLKEM768, "secp256r1", "x25519mlkem768", "ffdhe2048"}))
                .containsExactly(HYBRID, SECP256R1_MLKEM768);
    }

    @Test
    void strictPqNamedGroups_addsHybridGroup() {
        assertThat(TlsKeyExchangeModes.strictPqNamedGroups(new String[] {"x25519", "secp256r1"}))
                .containsExactly(HYBRID);
        assertThat(TlsKeyExchangeModes.strictPqNamedGroups(new String[0])).containsExactly(HYBRID);
    }

    @Test
    void apply_strictPq_putsHybridFirstAndKeepsOtherHybridGroups() throws SSLHandshakeException {
        SSLParameters parameters =
                parametersWithNamedGroups("x25519", "secp256r1mlkem768", "secp256r1", HYBRID, "ffdhe2048");
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).containsExactly(HYBRID, "secp256r1mlkem768");
    }

    @Test
    void apply_strictPq_addsHybridGroupWhenJvmExcludesIt() throws SSLHandshakeException {
        SSLParameters parameters = parametersWithNamedGroups("x25519", "secp256r1");
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).containsExactly(HYBRID);
    }

    @Test
    void apply_strictPq_setsHybridGroupWhenNamedGroupsUnset() throws SSLHandshakeException {
        assumeNamedGroupsSupported();
        SSLParameters parameters = new SSLParameters();
        TlsKeyExchangeModes.apply(parameters, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(TlsKeyExchangeModes.getNamedGroups(parameters)).containsExactly(HYBRID);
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

    /** The test JVM doesn't set jdk.tls.namedGroups, so its defaults include the hybrid group iff the JDK has it. */
    @Test
    void probeX25519MlKem768Support_matchesJvmDefaults() throws NoSuchAlgorithmException {
        String[] defaults =
                TlsKeyExchangeModes.getNamedGroups(SSLContext.getDefault().getDefaultSSLParameters());
        boolean enabledByDefault =
                defaults != null && Arrays.stream(defaults).anyMatch(group -> group.equalsIgnoreCase(HYBRID));
        assertThat(TlsKeyExchangeModes.probeX25519MlKem768Support()).isEqualTo(enabledByDefault);
    }

    @Test
    void offersNamedGroup_falseForTruncatedOrUnexpectedRecords() {
        assertThat(TlsKeyExchangeModes.offersNamedGroup(ByteBuffer.allocate(0), X25519MLKEM768_ID))
                .isFalse();
        // A handshake record header, truncated before the ClientHello.
        assertThat(TlsKeyExchangeModes.offersNamedGroup(
                        ByteBuffer.wrap(new byte[] {22, 3, 1, 0, 10, 1}), X25519MLKEM768_ID))
                .isFalse();
        // An alert record.
        assertThat(TlsKeyExchangeModes.offersNamedGroup(
                        ByteBuffer.wrap(new byte[] {21, 3, 3, 0, 2, 2, 40}), X25519MLKEM768_ID))
                .isFalse();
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

    /** Skips the current test on runtimes without {@code SSLParameters#getNamedGroups}, which was added in JDK 20. */
    private static void assumeNamedGroupsSupported() {
        try {
            assumeThat(TlsKeyExchangeModes.getNamedGroups(
                            SSLContext.getDefault().createSSLEngine().getSSLParameters()))
                    .isNotNull();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SSLParameters parametersWithNamedGroups(String... namedGroups) {
        assumeNamedGroupsSupported();
        SSLParameters parameters = new SSLParameters();
        TlsKeyExchangeModes.setNamedGroups(parameters, namedGroups);
        return parameters;
    }
}
