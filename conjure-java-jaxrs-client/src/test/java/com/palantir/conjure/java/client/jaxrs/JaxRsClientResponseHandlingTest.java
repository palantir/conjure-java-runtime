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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import feign.FeignException;
import feign.Response;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public final class JaxRsClientResponseHandlingTest extends TestBase {

    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> server = ExtensionsWrapper.toExtension(new MockWebServer());

    @Test
    public void rawResponseLeavesChunkedErrorBodyReadableByCaller() throws IOException {
        RawService client = client(RawService.class);
        server.getResource()
                .enqueue(new MockResponse()
                        .setResponseCode(400)
                        .addHeader("X-Value", "first")
                        .addHeader("x-value", "second")
                        .setChunkedBody("invalid request", 2));

        try (Response response = client.get()) {
            assertThat(response.status()).isEqualTo(400);
            assertThat(response.headers().get("X-VALUE")).containsExactly("first", "second");
            assertThat(new String(response.body().asInputStream().readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("invalid request");
        }
    }

    @Test
    public void typedResponseRejectsMalformedJsonAndRecoversOnNextCall() {
        StringService client = client(StringService.class);
        server.getResource().enqueue(new MockResponse().setBody("invalid"));
        server.getResource().enqueue(new MockResponse().setBody("\"valid\""));

        assertThatThrownBy(client::get).isInstanceOf(FeignException.class);
        assertThat(client.getWithPrefix()).isEqualTo("value: valid");
        assertThat(server.getResource().getRequestCount()).isEqualTo(2);
    }

    private <T> T client(Class<T> service) {
        return JaxRsClient.create(
                service,
                AGENT,
                NoOpHostEventsSink.INSTANCE,
                createTestConfig("http://localhost:" + server.getResource().getPort()));
    }

    public interface Service<T> {
        @GET
        @Path("/value")
        T get();
    }

    public interface RawService extends Service<Response> {}

    public interface StringService extends Service<String> {
        default String getWithPrefix() {
            return "value: " + get();
        }
    }
}
