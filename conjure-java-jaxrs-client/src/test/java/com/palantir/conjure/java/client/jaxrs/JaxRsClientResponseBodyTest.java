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

import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.DialogueException;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachments;
import feign.codec.DecodeException;
import jakarta.ws.rs.GET;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public final class JaxRsClientResponseBodyTest {

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2, 5, 8192, 8193, Integer.MAX_VALUE})
    public void jsonDecodingPreservesTheEntireBodyAndClosesTheResponse(int contentLength) {
        StreamingResponse response =
                new StreamingResponse(200, "\"雪\"".getBytes(StandardCharsets.UTF_8), contentLength);
        assertThat(client(response).value()).isEqualTo("雪");
        assertThat(response.closed).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 400, 429, 503})
    public void rawResponsesPreserveTheStreamAndTransferOwnershipToTheCaller(int status) throws IOException {
        byte[] bytes = new byte[] {1, 2, 3};
        StreamingResponse response = new StreamingResponse(status, bytes, bytes.length);
        try (Response raw = client(response).get()) {
            assertThat(raw).isSameAs(response);
            assertThat(response.closed).isFalse();
            assertThat(raw.code()).isEqualTo(status);
            assertThat(raw.body().available()).isEqualTo(bytes.length);
            assertThat(raw.body().readAllBytes()).isEqualTo(bytes);
        }
        assertThat(response.closed).isTrue();
    }

    @Test
    public void rawResponsesDoNotReadAheadWhenContentLengthIsIncorrect() throws IOException {
        byte[] bytes = new byte[16 * 1024];
        bytes[0] = 5;
        bytes[bytes.length - 1] = 9;
        StreamingResponse response = new StreamingResponse(200, bytes, 2);
        try (Response raw = client(response).get()) {
            assertThat(response.body().available()).isEqualTo(bytes.length);
            assertThat(raw.body().readAllBytes()).isEqualTo(bytes);
        }
        assertThat(response.closed).isTrue();
    }

    @Test
    public void malformedJsonClosesTheResponse() {
        StreamingResponse response = new StreamingResponse(200, new byte[] {'['}, 1);
        assertThatThrownBy(() -> client(response).list()).isInstanceOf(DecodeException.class);
        assertThat(response.closed).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void rejectWhitespaceButPreserveEmptyJsonResponses(boolean chunked) {
        for (String body : List.of(" \r\n", " ".repeat(9100))) {
            StreamingResponse response = jsonResponse(body, chunked);
            assertThatThrownBy(() -> client(response).list())
                    .isInstanceOf(DecodeException.class)
                    .hasCauseInstanceOf(MismatchedInputException.class);
            assertThat(response.closed).isTrue();
        }
        assertThat(client(jsonResponse("", chunked)).list()).isEmpty();
        assertThat(client(jsonResponse("null", chunked)).list()).isEmpty();
    }

    private static StreamingResponse jsonResponse(String body, boolean chunked) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return chunked
                ? new StreamingResponse(200, bytes, ImmutableListMultimap.of("Transfer-Encoding", "chunked"))
                : new StreamingResponse(200, bytes, bytes.length);
    }

    @Test
    public void onlyTheOuterOptionalRepresentsNoContent() {
        assertThat(client(new StreamingResponse(204, new byte[0], 0)).nested()).isEmpty();
        assertThat(client(jsonResponse("null", false)).nested()).contains(Optional.empty());
        assertThat(client(jsonResponse("null", false)).nestedList()).contains(Optional.empty());
        assertThat(client(jsonResponse("\"abc\"", false)).nested()).contains(Optional.of("abc"));
        assertThat(client(jsonResponse("[]", false)).nestedList()).contains(Optional.of(List.of()));
    }

    @Test
    public void nestedGuavaOptionalsDistinguishNoContentFromNull() {
        assertThat(client(new StreamingResponse(204, new byte[0], 0))
                        .nestedGuava()
                        .isPresent())
                .isFalse();
        assertThat(client(jsonResponse("null", false)).nestedGuava().get().isPresent())
                .isFalse();
        assertThat(client(jsonResponse("\"abc\"", false)).nestedGuava().get().get())
                .isEqualTo("abc");
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain; charset=iso-8859-1;", "text/plain; charset=iso-8859-1;  "})
    public void textCharsetAllowsTrailingEmptyParameter(String contentType) {
        StreamingResponse response = new StreamingResponse(
                200,
                "café".getBytes(StandardCharsets.ISO_8859_1),
                ImmutableListMultimap.of("Content-Type", contentType));
        assertThat(client(response).value()).isEqualTo("café");
        assertThat(response.closed).isTrue();
    }

    @Test
    public void unsupportedTextCharsetFailsAndClosesResponse() {
        StreamingResponse response = new StreamingResponse(
                200, new byte[] {1}, ImmutableListMultimap.of("Content-Type", "text/plain; charset=unsupported"));
        assertThatThrownBy(() -> client(response).value())
                .isInstanceOf(DecodeException.class)
                .hasCauseInstanceOf(UnsupportedCharsetException.class);
        assertThat(response.closed).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null"})
    public void scalarReturnTypeRejectsEmptyAndNullBodies(String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        StreamingResponse response = new StreamingResponse(200, bytes, bytes.length);
        assertThatThrownBy(() -> client(response).value())
                .isInstanceOf(DecodeException.class)
                .hasCauseInstanceOf(NullPointerException.class);
        assertThat(response.closed).isTrue();
    }

    @Test
    public void unexpectedNullBodyReportsResponseStatus() {
        StreamingResponse response = new StreamingResponse(201, new byte[0], 0);
        assertThatThrownBy(() -> client(response).value())
                .isInstanceOf(DecodeException.class)
                .cause()
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Unexpected null body")
                .hasMessageContaining("201");
        assertThat(response.closed).isTrue();
    }

    @Test
    public void listReturnTypePreservesNonEmptyBodies() {
        byte[] bytes = "[1, 2, 3]".getBytes(StandardCharsets.UTF_8);
        StreamingResponse response = new StreamingResponse(200, bytes, bytes.length);
        assertThat(client(response).list()).containsExactly(1, 2, 3);
        assertThat(response.closed).isTrue();
    }

    @Test
    public void typedBinaryResponseIsReadableAfterTheTransportCloses() throws IOException {
        byte[] bytes = new byte[] {0, -1, 7, 42};
        StreamingResponse response = new StreamingResponse(200, bytes, bytes.length);
        try (InputStream body = client(response).binary()) {
            assertThat(response.closed).isTrue();
            assertThat(body.readAllBytes()).isEqualTo(bytes);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 2})
    public void invalidContentLengthBoundsBufferingAndPreservesTheStream(int length) throws IOException {
        byte[] bytes = new byte[16 * 1024];
        bytes[0] = 5;
        bytes[bytes.length - 1] = 9;
        StreamingResponse response = new StreamingResponse(200, bytes, length);
        try (feign.Response raw = client(response).legacy()) {
            assertThat(response.closed).isFalse();
            assertThat(raw.body().length()).isNull();
            assertThat(response.body().available()).isGreaterThan(0);
            assertThat(raw.body().asInputStream().readAllBytes()).isEqualTo(bytes);
        }
        assertThat(response.closed).isTrue();
    }

    @Test
    public void smallResponseIsRepeatableAndReleasesTransportBeforeReturning() throws IOException {
        byte[] bytes = new byte[] {1, 2, 3};
        StreamingResponse response = new StreamingResponse(200, bytes, bytes.length);
        try (feign.Response raw = client(response).legacy()) {
            assertThat(response.closed).isTrue();
            assertThat(raw.body().isRepeatable()).isTrue();
            assertThat(raw.body().length()).isEqualTo(bytes.length);
            assertThat(raw.body().asInputStream().readAllBytes()).isEqualTo(bytes);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(10)
    public void asynchronousChannelsReadResponseBodiesOnTheCallerThread(boolean legacy) throws IOException {
        StreamingResponse response = jsonResponse("\"abc\"", false);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Service client = JaxRsClient.create(
                    Service.class,
                    (_endpoint, _request) -> {
                        SettableFuture<Response> future = SettableFuture.create();
                        return new SimpleForwardingListenableFuture<Response>(future) {
                            @Override
                            public void addListener(Runnable listener, Executor executor) {
                                // Complete only after Dialogue registers its callback to avoid a race with an immediate
                                // future.
                                super.addListener(listener, executor);
                                worker.execute(() -> future.set(response));
                            }
                        };
                    },
                    DefaultConjureRuntime.builder().build());
            if (legacy) {
                try (feign.Response raw = client.legacy()) {
                    assertThat(raw.body().isRepeatable()).isTrue();
                }
            } else {
                assertThat(client.value()).isEqualTo("abc");
            }
            assertThat(response.bodyAccess).isSameAs(Thread.currentThread());
            assertThat(response.closed).isTrue();
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void transportFailurePreservesTheCauseWithoutRetryingInTheProxy() {
        AtomicInteger attempts = new AtomicInteger();
        IOException failure = new IOException("Channel failed");
        Service client = JaxRsClient.create(
                Service.class,
                (_endpoint, _request) -> {
                    attempts.incrementAndGet();
                    return Futures.immediateFailedFuture(failure);
                },
                DefaultConjureRuntime.builder().build());

        assertThatThrownBy(client::value).isInstanceOf(DialogueException.class).hasCause(failure);
        assertThat(attempts.get()).isOne();
    }

    private static Service client(Response response) {
        return JaxRsClient.create(
                Service.class,
                (_endpoint, _request) -> Futures.immediateFuture(response),
                DefaultConjureRuntime.builder().build());
    }

    private interface Service {
        @GET
        Response get();

        @GET
        feign.Response legacy();

        @GET
        InputStream binary();

        @GET
        List<Integer> list();

        @GET
        Optional<Optional<String>> nested();

        @GET
        Optional<Optional<List<Integer>>> nestedList();

        @GET
        com.google.common.base.Optional<com.google.common.base.Optional<String>> nestedGuava();

        @GET
        String value();
    }

    private static final class StreamingResponse implements Response {
        private final int status;
        private final InputStream body;
        private final ListMultimap<String, String> headers;
        private final ResponseAttachments attachments = ResponseAttachments.create();
        private volatile Thread bodyAccess;
        private boolean closed;

        StreamingResponse(int status, byte[] bytes, int length) {
            this(status, bytes, ImmutableListMultimap.of("Content-Length", Integer.toString(length)));
        }

        StreamingResponse(int status, byte[] bytes, ListMultimap<String, String> headers) {
            this.status = status;
            body = new ByteArrayInputStream(bytes);
            this.headers = headers;
        }

        @Override
        public InputStream body() {
            bodyAccess = Thread.currentThread();
            return body;
        }

        @Override
        public int code() {
            return status;
        }

        @Override
        public ListMultimap<String, String> headers() {
            return headers;
        }

        @Override
        public ResponseAttachments attachments() {
            return attachments;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
