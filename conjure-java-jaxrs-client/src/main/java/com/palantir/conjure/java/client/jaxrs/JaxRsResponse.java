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

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.google.common.base.CharMatcher;
import com.google.common.base.Suppliers;
import com.google.common.net.HttpHeaders;
import com.google.common.net.MediaType;
import com.google.common.primitives.Ints;
import com.palantir.conjure.java.api.errors.UnknownRemoteException;
import com.palantir.conjure.java.client.jaxrs.internal.BinaryBodyBuffer;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.Response;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeNullPointerException;
import feign.codec.DecodeException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.Supplier;
import javax.annotation.Nullable;

/** The response decoder for one bound JAX-RS method. */
final class JaxRsResponse {
    private static final int MAX_BUFFER_SIZE = 8192;
    private static final CharMatcher TRAILING_PARAMETERS = CharMatcher.anyOf("; \t");

    private final ConjureRuntime runtime;
    private final boolean rawResponse;
    private final boolean legacyResponse;
    private final BodyReader reader;

    JaxRsResponse(
            Type type,
            ConjureRuntime runtime,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper,
            BinaryBodyBuffer responseBuffering) {
        this.runtime = runtime;
        rawResponse = type == Response.class;
        legacyResponse = type == feign.Response.class;
        reader = rawResponse || legacyResponse || type == void.class
                ? _response -> null
                : reader(jsonMapper.constructType(type), jsonMapper, cborMapper, responseBuffering);
    }

    Object deserialize(Response response) {
        if (rawResponse) {
            // The caller owns the response for all status codes, including errors.
            return response;
        }
        if (legacyResponse) {
            return LegacyFeignResponse.adapt(response);
        }
        try (response) {
            int code = response.code();
            if (code < 200 || code >= 300) {
                runtime.bodySerDe().emptyBodyDeserializer().deserialize(response);
                throw new UnknownRemoteException(code, "<unknown>");
            }
            try {
                return reader.read(response);
            } catch (IOException | RuntimeException e) {
                throw new DecodeException(e.getMessage(), e);
            }
        }
    }

    private static BodyReader reader(
            JavaType type, ObjectMapper jsonMapper, ObjectMapper cborMapper, BinaryBodyBuffer responseBuffering) {
        // The legacy decoder handled Java and then Guava optionals once each. Jackson handles nested values.
        boolean javaOptional = type.hasRawClass(Optional.class);
        JavaType inner = javaOptional ? type.containedTypeOrUnknown(0) : type;
        boolean guavaOptional = inner.hasRawClass(com.google.common.base.Optional.class);
        JavaType payload = guavaOptional ? inner.containedTypeOrUnknown(0) : inner;
        BodyReader value = valueReader(payload, jsonMapper, cborMapper, responseBuffering);
        BodyReader result = guavaOptional
                ? response -> response.code() == 204
                        ? com.google.common.base.Optional.absent()
                        : com.google.common.base.Optional.of(value.read(response))
                : value;
        return javaOptional
                ? response -> response.code() == 204 ? Optional.empty() : Optional.of(result.read(response))
                : result;
    }

    private static BodyReader valueReader(
            JavaType type, ObjectMapper jsonMapper, ObjectMapper cborMapper, BinaryBodyBuffer responseBuffering) {
        // Each endpoint has one result type. Cache its empty instance lazily for 204 and empty 200 responses.
        Supplier<Object> empty = Suppliers.memoize(() -> EmptyContainers.create(type.getRawClass(), jsonMapper));
        BodyReader body = type.hasRawClass(InputStream.class)
                ? response -> new ByteArrayInputStream(responseBuffering.read(response.body()))
                : contentReader(type, jsonMapper, cborMapper);
        return response -> {
            int code = response.code();
            if (code == 204) {
                return empty.get();
            }
            Object result = body.read(response);
            if (result != null) {
                return result;
            }
            if (code == 200) {
                return empty.get();
            }
            throw new SafeNullPointerException("Unexpected null body", SafeArg.of("status", code));
        };
    }

    private static BodyReader contentReader(JavaType type, ObjectMapper jsonMapper, ObjectMapper cborMapper) {
        ObjectReader json = jsonMapper.readerFor(type);
        Supplier<ObjectReader> cbor = Suppliers.memoize(() -> cborMapper.readerFor(type));
        return response -> {
            String contentType =
                    response.getFirstHeader(HttpHeaders.CONTENT_TYPE).orElse("");
            // Multiple or unrecognized content types fall back to JSON.
            if (contentType.startsWith("text/plain")
                    && response.headers().get(HttpHeaders.CONTENT_TYPE).size() == 1) {
                Preconditions.checkState(
                        type.hasRawClass(String.class), "Expected a String return type for text/plain");
                Charset charset = contentType.indexOf(';') < 0
                        ? StandardCharsets.UTF_8
                        : MediaType.parse(TRAILING_PARAMETERS.trimTrailingFrom(contentType))
                                .charset()
                                .or(StandardCharsets.UTF_8);
                return new String(response.body().readAllBytes(), charset);
            }
            ObjectReader selected = contentType.startsWith("application/cbor")
                            && response.headers().get(HttpHeaders.CONTENT_TYPE).size() == 1
                    ? cbor.get()
                    : json;
            Integer length = response.getFirstHeader(HttpHeaders.CONTENT_LENGTH)
                    .map(Ints::tryParse)
                    .orElse(null);
            return readValue(selected, response.body(), length);
        };
    }

    @Nullable
    private static Object readValue(ObjectReader reader, InputStream input, @Nullable Integer length)
            throws IOException {
        // Only a truly empty body gets the empty-container fallback. Jackson must reject whitespace-only JSON.
        int probeSize = length != null && length >= 0 && length <= MAX_BUFFER_SIZE ? length + 1 : 1;
        byte[] prefix = new byte[probeSize];
        int read = input.readNBytes(prefix, 0, probeSize);
        if (read == 0) {
            return null;
        }
        if (read < probeSize) {
            // Small bodies avoid Jackson's 8 KiB stream buffer.
            return reader.readValue(prefix, 0, read);
        }
        // Large, unknown and understated lengths stream the rest of the body after the prefix.
        return reader.readValue(new SequenceInputStream(new ByteArrayInputStream(prefix), input));
    }

    private interface BodyReader {
        @Nullable
        Object read(Response response) throws IOException;
    }
}
