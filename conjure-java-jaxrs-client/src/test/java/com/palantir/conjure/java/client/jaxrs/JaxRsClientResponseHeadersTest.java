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

package com.palantir.conjure.java.client.jaxrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.palantir.conjure.java.api.errors.ErrorType;
import com.palantir.conjure.java.api.errors.RemoteException;
import com.palantir.conjure.java.api.errors.SerializableError;
import com.palantir.conjure.java.api.errors.ServiceException;
import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.okhttp.HostMetricsRegistry;
import com.palantir.conjure.java.serialization.ObjectMappers;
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

public final class JaxRsClientResponseHeadersTest extends TestBase {

    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> server = ExtensionsWrapper.toExtension(new MockWebServer());

    @Test
    public void typedResponsesRespectContentTypeAndMultiplicity() {
        TestService client = client(TestService.class);
        server.getResource()
                .enqueue(new MockResponse()
                        .addHeader("content-TYPE", "application/json; charset=utf-8")
                        .setBody("\"json\""));
        server.getResource().enqueue(new MockResponse().setBody("\"default\""));
        server.getResource()
                .enqueue(new MockResponse()
                        .addHeader("content-TYPE", "text/plain")
                        .setBody("text"));
        server.getResource()
                .enqueue(new MockResponse()
                        .addHeader("Content-Type", "text/plain")
                        .addHeader("content-type", "application/json")
                        .setBody("\"multiple\""));

        assertThat(client.string()).isEqualTo("json");
        assertThat(client.string()).isEqualTo("default");
        assertThat(client.string()).isEqualTo("text");
        assertThat(client.string()).isEqualTo("multiple");
    }

    @Test
    public void jsonErrorsAndMalformedBodiesArePropagated() throws IOException {
        TestService client = client(TestService.class);
        String json = ObjectMappers.newServerJsonMapper()
                .writeValueAsString(SerializableError.forException(new ServiceException(ErrorType.INVALID_ARGUMENT)));
        server.getResource()
                .enqueue(new MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody(json));
        server.getResource()
                .enqueue(new MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("bad"));

        assertThatThrownBy(client::string).isInstanceOf(RemoteException.class);
        assertThatThrownBy(client::string).isInstanceOf(FeignException.class);
    }

    @Test
    public void rawResponsesRetainAllHeadersForInheritedGenericMethods() throws IOException {
        RawService client = client(RawService.class);
        server.getResource()
                .enqueue(new MockResponse()
                        .addHeader("Content-Type", "application/json")
                        .addHeader("X-Value", "first")
                        .addHeader("x-value", "second")
                        .setChunkedBody("\"raw\"", 2));

        try (Response response = client.get()) {
            assertThat(response.headers().get("CONTENT-type")).containsExactly("application/json");
            assertThat(response.headers().get("X-VALUE")).containsExactly("first", "second");
            assertThat(response.headers().get("absent")).isNull();
            assertThatThrownBy(() -> response.headers().clear()).isInstanceOf(UnsupportedOperationException.class);
            assertThat(new String(response.body().asInputStream().readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("\"raw\"");
        }
    }

    private <T> T client(Class<T> service) {
        return JaxRsClient.create(
                service,
                AGENT,
                new HostMetricsRegistry(),
                createTestConfig("http://localhost:" + server.getResource().getPort()));
    }

    public interface GenericService<T> {
        @GET
        @Path("/value")
        T get();
    }

    public interface RawService extends GenericService<Response> {}
}
