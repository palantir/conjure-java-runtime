/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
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

package com.palantir.conjure.java.client.jaxrs.encoding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.palantir.conjure.java.api.errors.QosException;
import com.palantir.conjure.java.api.errors.QosReason;
import com.palantir.conjure.java.api.errors.QosReason.DueTo;
import com.palantir.conjure.java.api.errors.QosReason.RetryHint;
import com.palantir.conjure.java.api.errors.QosReasons;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper;
import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.client.jaxrs.JaxRsClient;
import com.palantir.conjure.java.client.jaxrs.TestBase;
import com.palantir.conjure.java.client.jaxrs.TestService;
import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import jakarta.ws.rs.core.HttpHeaders;
import java.time.Duration;
import java.util.stream.Stream;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public final class QosErrorDecoderTest extends TestBase {

    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> server = ExtensionsWrapper.toExtension(new MockWebServer());

    private TestService client;

    @BeforeEach
    public void before() {
        ClientConfiguration config = ClientConfiguration.builder()
                .from(createTestConfig(
                        "http://localhost:" + server.getResource().getPort()))
                .serverQoS(ClientConfiguration.ServerQoS.PROPAGATE_429_and_503_TO_CALLER)
                .maxNumRetries(0)
                .build();
        client = JaxRsClient.create(TestService.class, AGENT, NoOpHostEventsSink.INSTANCE, config);
    }

    static Stream<QosReason> reasons() {
        return Stream.of(
                QosReason.builder().reason("client-qos-response").build(),
                QosReason.builder()
                        .reason("client-qos-response")
                        .dueTo(DueTo.CUSTOM)
                        .retryHint(RetryHint.DO_NOT_RETRY)
                        .build());
    }

    @ParameterizedTest
    @MethodSource("reasons")
    public void http_429_throw_qos_throttle(QosReason reason) {
        enqueue(429, reason);
        assertThatThrownBy(client::string).isInstanceOfSatisfying(QosException.Throttle.class, throttle -> {
            assertThat(throttle.getRetryAfter()).isEmpty();
            assertThat(throttle.getReason()).isEqualTo(reason);
        });
    }

    @Test
    public void http_429_throw_qos_throttle_with_retry_after() {
        server.getResource().enqueue(new MockResponse().setResponseCode(429).setHeader(HttpHeaders.RETRY_AFTER, "5"));
        assertThatThrownBy(client::string)
                .isInstanceOfSatisfying(
                        QosException.Throttle.class,
                        e -> assertThat(e.getRetryAfter()).contains(Duration.ofSeconds(5)));
    }

    @ParameterizedTest
    @MethodSource("reasons")
    public void http_503_throw_qos_unavailable(QosReason reason) {
        enqueue(503, reason);
        assertThatThrownBy(client::string)
                .isInstanceOfSatisfying(
                        QosException.Unavailable.class,
                        unavailable -> assertThat(unavailable.getReason()).isEqualTo(reason));
    }

    private void enqueue(int code, QosReason reason) {
        MockResponse response = new MockResponse().setResponseCode(code);
        QosReasons.encodeToResponse(reason, response, MockResponse::setHeader);
        server.getResource().enqueue(response);
    }
}
