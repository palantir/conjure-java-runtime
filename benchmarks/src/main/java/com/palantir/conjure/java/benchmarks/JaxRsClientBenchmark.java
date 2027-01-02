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

package com.palantir.conjure.java.benchmarks;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.util.concurrent.Futures;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.client.jaxrs.JaxRsClient;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.conjure.java.config.ssl.TrustContext;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachments;
import com.palantir.dialogue.core.BaseUrl;
import com.palantir.dialogue.hc5.ApacheHttpClientChannels;
import io.undertow.Undertow;
import io.undertow.util.Headers;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@OutputTimeUnit(TimeUnit.SECONDS)
public class JaxRsClientBenchmark {
    private static final List<String> TAGS = List.of("one", "two words", "a+b");
    private static final String JSON = "[\"one\",\"two words\",\"a+b\"]";

    @Path("/items")
    @Produces("application/json")
    public interface Items {
        @GET
        @Path("ping")
        void ping();

        @GET
        @Path("{id}")
        List<String> get(
                @PathParam("id") String id,
                @QueryParam("tag") List<String> tags,
                @HeaderParam("X-Request-Id") String requestId);

        @POST
        @Consumes("application/json")
        List<String> post(List<String> items);
    }

    @Benchmark
    public final Items create(Local state) {
        return JaxRsClient.create(Items.class, state.channel, state.runtime);
    }

    @Benchmark
    public final void ping(Local state) {
        state.items.ping();
    }

    @Benchmark
    public final List<String> get(Local state) {
        return state.items.get("a/b", TAGS, "request");
    }

    @Benchmark
    public final List<String> post(Local state) {
        return state.items.post(TAGS);
    }

    @Benchmark
    public final List<String> httpGet(Loopback state) {
        return state.items.get("a/b", TAGS, "request");
    }

    /** Include Dialogue URL rendering and serialization while isolating the adapter from socket I/O. */
    @State(Scope.Benchmark)
    public static class Local {
        private final ConjureRuntime runtime = DefaultConjureRuntime.builder().build();
        private Channel channel;
        private Items items;

        @Setup
        public final void before() throws IOException {
            BaseUrl base = BaseUrl.of(URI.create("http://localhost").toURL());
            channel = (endpoint, request) -> {
                String path = base.render(endpoint, request).getFile();
                if (path.equals("/items/ping")) {
                    return Futures.immediateFuture(new LocalResponse(204, new byte[0]));
                }
                if (path.equals("/items")) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    try {
                        request.body().orElseThrow().writeTo(output);
                    } catch (IOException e) {
                        return Futures.immediateFailedFuture(e);
                    }
                    return Futures.immediateFuture(new LocalResponse(200, output.toByteArray()));
                }
                if (!path.equals("/items/a%2Fb?tag=one&tag=two%20words&tag=a%2Bb")
                        || !request.headerParams().containsEntry("X-Request-Id", "request")) {
                    throw new IllegalStateException("Invalid benchmark request " + path);
                }
                return Futures.immediateFuture(new LocalResponse(200, LocalResponse.BODY));
            };
            items = JaxRsClient.create(Items.class, channel, runtime);
        }
    }

    private static final class LocalResponse implements Response {
        private static final byte[] BODY = JSON.getBytes(StandardCharsets.UTF_8);
        private static final ListMultimap<String, String> HEADERS = ImmutableListMultimap.of(
                "Content-Type", "application/json", "Content-Length", Integer.toString(BODY.length));

        private final int code;
        private final InputStream body;
        private final ResponseAttachments attachments = ResponseAttachments.create();

        LocalResponse(int code, byte[] bytes) {
            this.code = code;
            this.body = new ByteArrayInputStream(bytes);
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public int code() {
            return code;
        }

        @Override
        public ListMultimap<String, String> headers() {
            return code == 204 ? ImmutableListMultimap.of() : HEADERS;
        }

        @Override
        public ResponseAttachments attachments() {
            return attachments;
        }

        @Override
        public void close() {
            // The byte array stream holds no resources.
        }
    }

    @State(Scope.Benchmark)
    public static class Loopback {
        private Undertow server;
        private ApacheHttpClientChannels.CloseableClient client;
        private Items items;

        @Setup
        public final void before() {
            server = Undertow.builder()
                    .addHttpListener(0, "127.0.0.1")
                    .setIoThreads(2)
                    .setHandler(exchange -> {
                        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
                        exchange.getResponseSender().send(JSON);
                    })
                    .build();
            server.start();
            InetSocketAddress address =
                    (InetSocketAddress) server.getListenerInfo().get(0).getAddress();
            String uri = "http://127.0.0.1:" + address.getPort();
            TrustContext trust = SslSocketFactories.createTrustContext(Map.of());
            ClientConfiguration config = ClientConfigurations.of(
                    List.of(uri),
                    trust.sslSocketFactory(),
                    trust.x509TrustManager(),
                    UserAgent.of(UserAgent.Agent.of("benchmark", "1.0.0")));
            client = ApacheHttpClientChannels.createCloseableHttpClient(config, "benchmark");
            items = JaxRsClient.create(
                    Items.class,
                    ApacheHttpClientChannels.createSingleUri(uri, client),
                    DefaultConjureRuntime.builder().build());
        }

        @TearDown
        public final void after() throws IOException {
            try {
                client.close();
            } finally {
                server.stop();
            }
        }
    }
}
