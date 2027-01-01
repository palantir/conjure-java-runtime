/*
 * (c) Copyright 2027 Palantir Technologies Inc. All rights reserved.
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

package com.palantir.conjure.java.client.jaxrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.conjure.java.config.ssl.TrustContext;
import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import scala.Option;

public final class JaxRsScalaClientTest {
    @Test
    public void scalaOptionsRoundTripAndNoContentReturnsNone() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setBody("\"response\""));
            server.enqueue(new MockResponse().setBody("null"));
            server.enqueue(new MockResponse().setResponseCode(204));

            TrustContext trust = SslSocketFactories.createTrustContext(Map.of());
            UserAgent agent = UserAgent.of(UserAgent.Agent.of("test", "1.0.0"));
            ClientConfiguration config = ClientConfigurations.of(
                    List.of("http://localhost:" + server.getPort()),
                    trust.sslSocketFactory(),
                    trust.x509TrustManager(),
                    agent);
            Service client = JaxRsScalaClient.create(Service.class, agent, NoOpHostEventsSink.INSTANCE, config);

            assertThat(client.save(Option.apply("request"))).isEqualTo(Option.apply("response"));
            assertThat(server.takeRequest(5, TimeUnit.SECONDS).getBody().readUtf8())
                    .isEqualTo("\"request\"");

            assertThat(client.save(Option.empty())).isEqualTo(Option.empty());
            assertThat(server.takeRequest(5, TimeUnit.SECONDS).getBody().readUtf8())
                    .isEqualTo("null");

            assertThat(client.save(Option.apply("ignored"))).isEqualTo(Option.empty());
        }
    }

    private interface Service {
        @POST
        @Path("save")
        Option<String> save(Option<String> input);
    }
}
