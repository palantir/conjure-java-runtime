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

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.util.concurrent.Futures;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachments;
import jakarta.ws.rs.GET;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public final class JaxRsClientResponseBodyTest {

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2, 5, 8192, 8193, Integer.MAX_VALUE})
    public void jsonDecodingPreservesTheEntireBodyAndClosesTheResponse(int contentLength) {
        StreamingResponse response = new StreamingResponse("\"雪\"".getBytes(StandardCharsets.UTF_8), contentLength);
        assertThat(client(response).value()).isEqualTo("雪");
        assertThat(response.closed).isTrue();
    }

    @Test
    public void underestimatedContentLengthBoundsBufferingAndPreservesTheStream() throws IOException {
        byte[] bytes = new byte[16 * 1024];
        bytes[0] = 5;
        bytes[bytes.length - 1] = 9;
        StreamingResponse response = new StreamingResponse(bytes, 2);
        try (feign.Response raw = client(response).get()) {
            assertThat(response.closed).isFalse();
            assertThat(response.body().available()).isGreaterThan(0);
            assertThat(raw.body().asInputStream().readAllBytes()).isEqualTo(bytes);
        }
        assertThat(response.closed).isTrue();
    }

    @Test
    public void smallResponseIsRepeatableAndReleasesTransportBeforeReturning() throws IOException {
        byte[] bytes = new byte[] {1, 2, 3};
        StreamingResponse response = new StreamingResponse(bytes, bytes.length);
        try (feign.Response raw = client(response).get()) {
            assertThat(response.closed).isTrue();
            assertThat(raw.body().isRepeatable()).isTrue();
            assertThat(raw.body().asInputStream().readAllBytes()).isEqualTo(bytes);
        }
    }

    private static Service client(Response response) {
        return JaxRsClient.create(
                Service.class,
                (_endpoint, _request) -> Futures.immediateFuture(response),
                DefaultConjureRuntime.builder().build());
    }

    private interface Service {
        @GET
        feign.Response get();

        @GET
        String value();
    }

    private static final class StreamingResponse implements Response {
        private final InputStream body;
        private final ListMultimap<String, String> headers;
        private final ResponseAttachments attachments = ResponseAttachments.create();
        private boolean closed;

        StreamingResponse(byte[] bytes, int length) {
            body = new ByteArrayInputStream(bytes);
            headers = ImmutableListMultimap.of("Content-Length", Integer.toString(length));
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public int code() {
            return 200;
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
