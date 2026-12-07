/*
 * (c) Copyright 2017 Palantir Technologies Inc. All rights reserved.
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
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableList;
import com.google.common.net.HostAndPort;
import com.palantir.conjure.java.api.config.service.ProxyConfiguration;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.api.config.ssl.SslConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.Test;

public final class ClientConfigurationsTest {

    private static final ImmutableList<String> uris = ImmutableList.of("uri");

    @SuppressWarnings("for-rollout:deprecation")
    @Test
    public void testFromServiceConfig_fillsInDefaults() {
        ServiceConfiguration serviceConfig = ServiceConfiguration.builder()
                .uris(uris)
                .security(SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks")))
                .build();
        ClientConfiguration actual = ClientConfigurations.of(serviceConfig);

        assertThat(actual.sslSocketFactory()).isNotNull();
        assertThat(actual.trustManager()).isNotNull();
        assertThat(actual.uris()).containsExactlyElementsOf(uris);
        assertThat(actual.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(actual.readTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(actual.writeTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(actual.enableGcmCipherSuites()).isTrue();
        assertThat(actual.enableHttp2()).isEmpty();
        assertThat(actual.tlsKeyExchangeMode()).isEmpty();
        assertThat(actual.fallbackToCommonNameVerification()).isFalse();
        assertThat(actual.proxy().select(URI.create("https://foo"))).containsExactly(Proxy.NO_PROXY);
        assertThat(actual.taggedMetricRegistry()).isSameAs(DefaultTaggedMetricRegistry.getDefault());
    }

    @Test
    public void testFromServiceConfig_tlsKeyExchangeMode() {
        for (TlsKeyExchangeMode mode : TlsKeyExchangeMode.values()) {
            ServiceConfiguration serviceConfig = ServiceConfiguration.builder()
                    .uris(uris)
                    .security(SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks")))
                    .tlsKeyExchangeMode(mode)
                    .build();
            assertThat(ClientConfigurations.of(serviceConfig).tlsKeyExchangeMode())
                    .contains(mode);
        }
    }

    @Test
    public void testFromServiceConfig_trustsOnlyConfiguredCas() throws Exception {
        Path trustStorePath = Paths.get("src/test/resources/trustStore.jks");
        KeyStore trustStore = KeyStore.getInstance("JKS");
        try (InputStream in = Files.newInputStream(trustStorePath)) {
            trustStore.load(in, null);
        }
        Set<Certificate> configuredCertificates = new HashSet<>();
        for (String alias : Collections.list(trustStore.aliases())) {
            configuredCertificates.add(trustStore.getCertificate(alias));
        }
        assertThat(configuredCertificates).isNotEmpty();

        ServiceConfiguration serviceConfig = ServiceConfiguration.builder()
                .uris(uris)
                .security(SslConfiguration.builder()
                        .trustStorePath(trustStorePath)
                        .trustDefaultCas(false)
                        .build())
                .build();
        ClientConfiguration actual = ClientConfigurations.of(serviceConfig);

        assertThat(Set.<Certificate>of(actual.trustManager().getAcceptedIssuers()))
                .containsExactlyInAnyOrderElementsOf(configuredCertificates);
    }

    @Test
    public void testFromParameters_fillsInDefaults() {
        SSLSocketFactory sslFactory = mock(SSLSocketFactory.class);
        X509TrustManager trustManager = mock(X509TrustManager.class);
        ClientConfiguration actual = ClientConfigurations.of(uris, sslFactory, trustManager);

        assertThat(actual.sslSocketFactory()).isEqualTo(sslFactory);
        assertThat(actual.trustManager()).isEqualTo(trustManager);
        assertThat(actual.uris()).containsExactlyElementsOf(uris);
        assertThat(actual.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(actual.readTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(actual.writeTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(actual.enableGcmCipherSuites()).isTrue();
        assertThat(actual.enableHttp2()).isEmpty();
        assertThat(actual.tlsKeyExchangeMode()).isEmpty();
        assertThat(actual.fallbackToCommonNameVerification()).isFalse();
        assertThat(actual.proxy().select(URI.create("https://foo"))).containsExactly(Proxy.NO_PROXY);
    }

    @Test
    public void meshProxy_maxRetriesMustBe0() throws Exception {
        assertThatThrownBy(() -> ClientConfigurations.of(meshProxyServiceConfig(uris, 2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("If meshProxy is configured then maxNumRetries must be 0");

        ClientConfiguration validConfig = ClientConfigurations.of(meshProxyServiceConfig(uris, 0));
        assertThat(validConfig.meshProxy()).contains(HostAndPort.fromParts("localhost", 1234));
        assertThat(validConfig.maxNumRetries()).isZero();
    }

    @Test
    public void meshProxy_exactlyOneUri() throws Exception {
        assertThatThrownBy(() -> ClientConfigurations.of(meshProxyServiceConfig(ImmutableList.of("uri1", "uri2"), 0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("If meshProxy is configured then uris must contain exactly 1 URI");
    }

    @SuppressWarnings("for-rollout:deprecation")
    @Test
    public void overriding_tagged_metric_registry_is_convenient() {
        ServiceConfiguration serviceConfig = ServiceConfiguration.builder()
                .uris(uris)
                .security(SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks")))
                .build();

        ClientConfiguration overridden = ClientConfiguration.builder()
                .from(ClientConfigurations.of(serviceConfig))
                .taggedMetricRegistry(new DefaultTaggedMetricRegistry())
                .build();

        assertThat(overridden.taggedMetricRegistry()).isNotSameAs(DefaultTaggedMetricRegistry.getDefault());
    }

    @Test
    public void sensible_equality_and_hashcode() {
        SslConfiguration sslConfiguration = SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks"));
        SSLSocketFactory socketFactory = SslSocketFactories.createSslSocketFactory(sslConfiguration);
        X509TrustManager x509TrustManager = SslSocketFactories.createX509TrustManager(sslConfiguration);

        ClientConfiguration instance1 = ClientConfigurations.of(uris, socketFactory, x509TrustManager);
        ClientConfiguration instance2 = ClientConfigurations.of(uris, socketFactory, x509TrustManager);

        assertThat(instance1).isEqualTo(instance2);
        assertThat(instance1).hasSameHashCodeAs(instance2);
    }

    @Test
    public void systemEnvUri() {
        // How environment variables for https proxy look like.
        InetSocketAddress inetSocketAddress = ClientConfigurations.createInetSocketAddress("http://localhost:8888/");
        assertThat(inetSocketAddress.getHostString()).isEqualTo("localhost");
        assertThat(inetSocketAddress.getPort()).isEqualTo(8888);
        assertThat(inetSocketAddress.getAddress())
                .as("Address should not be resolved")
                .isNull();
    }

    @SuppressWarnings("for-rollout:deprecation")
    @Test
    public void testProxyAddressIsNotResolved() {
        ProxySelector selector = ClientConfigurations.createProxySelector(ProxyConfiguration.of("localhost:80"));
        List<Proxy> selected = selector.select(URI.create("https://foo"));
        assertThat(selected)
                .hasOnlyOneElementSatisfying(proxy -> assertThat(proxy.address())
                        .isInstanceOfSatisfying(
                                InetSocketAddress.class,
                                address -> assertThat(address.getAddress())
                                        .as("The address must not be resolved")
                                        .isNull()));
    }

    @Test
    public void socksProxy() {
        String uri = "https://localhost:8080";
        ProxySelector selector = ClientConfigurations.of(ServiceConfiguration.builder()
                        .addUris(uri)
                        .security(SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks")))
                        .proxy(ProxyConfiguration.socks("localhost:1234"))
                        .maxNumRetries(1)
                        .build())
                .proxy();

        List<Proxy> proxies = selector.select(URI.create(uri));
        assertThat(proxies).hasSize(1).allSatisfy(proxy -> {
            assertThat(proxy.type()).isEqualTo(Proxy.Type.SOCKS);
            assertThat(proxy.address()).isInstanceOfSatisfying(InetSocketAddress.class, address -> {
                assertThat(address.getHostString()).isEqualTo("localhost");
                assertThat(address.getPort()).isEqualTo(1234);
            });
        });
    }

    private ServiceConfiguration meshProxyServiceConfig(List<String> theUris, int maxNumRetries) {
        return ServiceConfiguration.builder()
                .uris(theUris)
                .security(SslConfiguration.of(Paths.get("src/test/resources/trustStore.jks")))
                .proxy(ProxyConfiguration.mesh("localhost:1234"))
                .maxNumRetries(maxNumRetries)
                .build();
    }
}
