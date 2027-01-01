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
import com.palantir.dialogue.Response;
import com.palantir.logsafe.exceptions.SafeUncheckedIoException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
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
            assertThat(response.code()).isEqualTo(400);
            assertThat(response.headers().get("X-VALUE")).containsExactly("first", "second");
            assertThat(response.getFirstHeader("x-vAlUe")).contains("first");
            assertThat(response.headers().get("missing")).isEmpty();
            assertThat(response.getFirstHeader("missing")).isEmpty();
            assertThat(new String(response.body().readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("invalid request");
        }
    }

    @Test
    public void typedResponseRejectsMalformedJsonAndRecoversOnNextCall() {
        StringService client = client(StringService.class);
        server.getResource().enqueue(new MockResponse().setBody("invalid"));
        server.getResource().enqueue(new MockResponse().setBody("\"valid\""));

        assertThatThrownBy(client::get).isInstanceOf(SafeUncheckedIoException.class);
        assertThat(client.getWithPrefix()).isEqualTo("value: valid");
        assertThat(server.getResource().getRequestCount()).isEqualTo(2);
    }

    @Test
    public void decodesTextIncludingEmptyBodiesAndUtf8Charset() {
        StringService client = client(StringService.class);
        server.getResource()
                .enqueue(new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody(""));
        server.getResource()
                .enqueue(new MockResponse()
                        .setHeader("content-TYPE", "text/plain")
                        .setBody("text"));
        server.getResource()
                .enqueue(new MockResponse()
                        .setHeader("Content-Type", "text/plain; charset=utf-8")
                        .setBody("雪"));

        assertThat(client.get()).isEmpty();
        assertThat(client.get()).isEqualTo("text");
        assertThat(client.get()).isEqualTo("雪");
    }

    @Test
    public void fallsBackToJsonForAbsentOrAmbiguousContentType() {
        StringService client = client(StringService.class);
        server.getResource().enqueue(new MockResponse().setBody("\"default\""));
        server.getResource()
                .enqueue(new MockResponse()
                        .addHeader("Content-Type", "text/plain")
                        .addHeader("content-type", "application/json")
                        .setBody("\"multiple\""));
        server.getResource()
                .enqueue(new MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("\"json\""));

        assertThat(client.get()).isEqualTo("default");
        assertThat(client.get()).isEqualTo("multiple");
        assertThat(client.get()).isEqualTo("json");
    }

    @Test
    public void dynamicHeadersApplyOnlyToTheCurrentRequest() throws InterruptedException {
        PostService client = client(PostService.class);
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        server.getResource().enqueue(new MockResponse().setResponseCode(204));

        client.post("application/vnd.example+json", "first", "value");
        client.post(null, null, "other");

        RecordedRequest first = server.getResource().takeRequest(5, TimeUnit.SECONDS);
        assertThat(first.getHeader("Content-Type")).isEqualTo("application/vnd.example+json");
        assertThat(first.getHeader("X-Id")).isEqualTo("first");
        assertThat(first.getBody().readUtf8()).isEqualTo("\"value\"");
        RecordedRequest second = server.getResource().takeRequest(5, TimeUnit.SECONDS);
        assertThat(second.getHeader("Content-Type")).isEqualTo("application/json");
        assertThat(second.getHeader("X-Id")).isNull();
        assertThat(second.getBody().readUtf8()).isEqualTo("\"other\"");
    }

    @Test
    public void concurrentCallsKeepPathQueryAndHeaderValuesTogether() throws Exception {
        EchoService client = client(EchoService.class);
        server.getResource().setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody(request.getHeader("X-Id") + " " + request.getPath());
            }
        });
        List<Callable<String>> calls = new ArrayList<>();
        for (int index = 0; index < 32; index++) {
            String id = Integer.toString(index);
            calls.add(() -> client.echo(id, List.of(id, "a+b", id), id));
        }
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<String>> responses = executor.invokeAll(calls, 15, TimeUnit.SECONDS);
            for (int index = 0; index < responses.size(); index++) {
                assertThat(responses.get(index).get())
                        .isEqualTo(index + " /echo/" + index + "?q=" + index + "&q=a%2Bb&q=" + index);
            }
        } finally {
            executor.shutdownNow();
        }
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

    public interface PostService {
        @POST
        void post(@HeaderParam("content-TYPE") String contentType, @HeaderParam("X-Id") String id, String body);
    }

    public interface EchoService {
        @GET
        @Path("/echo/{id}")
        String echo(
                @PathParam("id") String id, @QueryParam("q") List<String> query, @HeaderParam("X-Id") String header);
    }

    public interface StringService extends Service<String> {
        default String getWithPrefix() {
            return "value: " + get();
        }
    }
}
