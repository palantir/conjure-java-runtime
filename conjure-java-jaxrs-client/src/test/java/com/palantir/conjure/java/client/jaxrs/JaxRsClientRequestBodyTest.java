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
import com.palantir.logsafe.exceptions.SafeUncheckedIoException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

public final class JaxRsClientRequestBodyTest extends TestBase {
    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> server = ExtensionsWrapper.toExtension(new MockWebServer());

    private Service client;

    @BeforeEach
    public void before() {
        client = JaxRsClient.create(
                Service.class,
                AGENT,
                NoOpHostEventsSink.INSTANCE,
                createTestConfig("http://localhost:" + server.getResource().getPort()));
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"application/cbor", "application/json"})
    public void declaredCborEncodingSurvivesDynamicContentType(String contentType) throws InterruptedException {
        client.cbor(contentType, "hi");

        RecordedRequest request = takeRequest();
        assertThat(request.getHeader("Content-Type")).isEqualTo("application/cbor");
        assertThat(request.getBody().readByteArray()).containsExactly(0x62, 'h', 'i');
    }

    @Test
    public void dynamicContentTypeAloneDoesNotChangeTheJsonEncoder() throws InterruptedException {
        client.dynamic("text/plain", "hi");

        RecordedRequest request = takeRequest();
        assertThat(request.getHeader("Content-Type")).isEqualTo("text/plain");
        assertThat(request.getBody().readUtf8()).isEqualTo("\"hi\"");
    }

    @Test
    public void declaredTextWithDynamicHeaderPreservesJsonEncodingAndTheDeclaredLabel() throws InterruptedException {
        client.text("application/json", "hi");

        RecordedRequest request = takeRequest();
        assertThat(request.getHeader("Content-Type")).isEqualTo("text/plain");
        assertThat(request.getBody().readUtf8()).isEqualTo("\"hi\"");
    }

    @Test
    public void duplicateFormNamesUseTheLastNonNullArgument() throws InterruptedException {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client.form("first", null);
        client.form("first", "second");

        assertThat(takeRequest().getBody().readUtf8()).isEqualTo("{\"a\":\"first\"}");
        assertThat(takeRequest().getBody().readUtf8()).isEqualTo("{\"a\":\"second\"}");
    }

    @Test
    public void emptyBinaryBodyOnlySendsExplicitContentType() throws InterruptedException {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client.binary(InputStream.nullInputStream());
        client.typedBinary(InputStream.nullInputStream());

        RecordedRequest untyped = takeRequest();
        assertThat(untyped.getHeader("Content-Type")).isNull();
        assertThat(untyped.getBodySize()).isZero();
        RecordedRequest typed = takeRequest();
        assertThat(typed.getHeader("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(typed.getBodySize()).isZero();
    }

    @Test
    public void closeFailurePreservesBufferedData() throws InterruptedException {
        AtomicBoolean closed = new AtomicBoolean();
        client.binary(new ByteArrayInputStream(new byte[] {42}) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                throw new IOException("close failed");
            }
        });

        assertThat(closed).isTrue();
        RecordedRequest request = takeRequest();
        assertThat(request.getHeader("Content-Type")).isEqualTo("application/json");
        assertThat(request.getBody().readByteArray()).containsExactly(42);
    }

    @Test
    public void nullBodyIsRejectedBeforeEncoding() {
        assertThatThrownBy(() -> client.binary(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(server.getResource().getRequestCount()).isZero();
    }

    @Test
    public void unsupportedTextBodyFailsBeforeDispatch() {
        assertThatThrownBy(() -> client.invalidText(1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(server.getResource().getRequestCount()).isZero();
    }

    @Test
    public void encodingErrorsPreserveTheOriginalFailure() throws IOException {
        InputStream closed = InputStream.nullInputStream();
        closed.close();
        assertThatThrownBy(() -> client.binary(closed))
                .isInstanceOf(SafeUncheckedIoException.class)
                .hasCauseInstanceOf(IOException.class);
        UncheckedIOException readFailure = new UncheckedIOException(new IOException("read failed"));
        assertThatThrownBy(() -> client.binary(failingStream(readFailure))).isSameAs(readFailure);
        assertThat(server.getResource().getRequestCount()).isZero();
    }

    private static InputStream failingStream(RuntimeException failure) {
        return new InputStream() {
            @Override
            public int read() {
                throw failure;
            }

            @Override
            public int read(byte[] _bytes, int _offset, int _length) {
                throw failure;
            }
        };
    }

    private RecordedRequest takeRequest() throws InterruptedException {
        return server.getResource().takeRequest(5, TimeUnit.SECONDS);
    }

    private interface Service {
        @POST
        @Consumes("application/cbor")
        void cbor(@HeaderParam("Content-Type") String type, String body);

        @POST
        void dynamic(@HeaderParam("Content-Type") String type, String body);

        @POST
        @Consumes("text/plain")
        void text(@HeaderParam("Content-Type") String type, String body);

        @POST
        void form(@FormParam("a") String first, @FormParam("a") String second);

        @POST
        void binary(InputStream input);

        @POST
        @Consumes("application/octet-stream")
        void typedBinary(InputStream input);

        @POST
        @Consumes("text/plain")
        void invalidText(Integer body);
    }
}
