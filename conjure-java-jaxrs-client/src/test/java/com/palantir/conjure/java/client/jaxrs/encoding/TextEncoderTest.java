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

package com.palantir.conjure.java.client.jaxrs.encoding;

import static org.assertj.core.api.Assertions.assertThat;

import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper;
import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.client.jaxrs.JaxRsClient;
import com.palantir.conjure.java.client.jaxrs.TestBase;
import com.palantir.conjure.java.okhttp.HostMetricsRegistry;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.MediaType;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public final class TextEncoderTest extends TestBase {

    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> serverResource = ExtensionsWrapper.toExtension(new MockWebServer());

    MockWebServer server;

    private Service service;

    @BeforeEach
    public void before() {
        this.server = serverResource.getResource();
        service = JaxRsClient.create(
                Service.class,
                AGENT,
                new HostMetricsRegistry(),
                createTestConfig("http://localhost:" + server.getPort()));
        server.enqueue(new MockResponse().setBody("{}"));
    }

    @Test
    public void testTextEncoder_doesNotPerformJsonEscaping() throws InterruptedException {
        String testString = "\"string\"";
        service.post(testString);

        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertThat(request.getHeader("Content-Type")).isEqualTo(MediaType.TEXT_PLAIN);
        assertThat(request.getBody().readUtf8()).isEqualTo(testString);
    }

    @Test
    public void defaultMethodOnNonPublicServiceDelegatesToEndpoint() throws InterruptedException {
        service.postQuoted("example");

        assertThat(server.takeRequest(5, TimeUnit.SECONDS).getBody().readUtf8()).isEqualTo("\"example\"");
    }

    @Test
    public void defaultAndExplicitJsonBodiesUseJsonEscaping() throws InterruptedException {
        server.enqueue(new MockResponse().setBody("{}"));
        service.postDefault("\"string\"");
        service.postJson("\"string\"");

        for (int index = 0; index < 2; index++) {
            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request.getHeader("Content-Type")).isEqualTo(MediaType.APPLICATION_JSON);
            assertThat(request.getBody().readUtf8()).isEqualTo("\"\\\"string\\\"\"");
        }
    }

    @Test
    public void binaryRequestPreservesArbitraryBytes() throws InterruptedException {
        byte[] bytes = new byte[] {0, -1, 5, 9};
        service.postBinary(new ByteArrayInputStream(bytes));

        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertThat(request.getHeader("Content-Type")).isEqualTo(MediaType.APPLICATION_OCTET_STREAM);
        assertThat(request.getBody().readByteArray()).isEqualTo(bytes);
    }

    @Path("/")
    interface Service {
        default Object postQuoted(String value) {
            return post("\"" + value + "\"");
        }

        @POST
        @Consumes(MediaType.TEXT_PLAIN)
        Object post(String test);

        @POST
        Object postDefault(String value);

        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        Object postJson(String value);

        @POST
        @Consumes(MediaType.APPLICATION_OCTET_STREAM)
        Object postBinary(InputStream value);
    }
}
