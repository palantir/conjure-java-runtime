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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.google.common.collect.Multimap;
import com.google.common.collect.Multimaps;
import com.google.common.net.HttpHeaders;
import com.google.common.primitives.Ints;
import com.google.common.reflect.TypeToken;
import com.palantir.conjure.java.api.errors.UnknownRemoteException;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.Response;
import feign.FeignException;
import feign.MethodMetadata;
import feign.Request;
import feign.codec.DecodeException;
import feign.codec.Decoder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.Optional;
import javax.annotation.Nullable;

final class JaxRsResponse {
    private static final int MAX_BUFFER_SIZE = 8192;
    private final ConjureRuntime runtime;
    private final Decoder decoder;
    private final Type type;
    private final Request.HttpMethod method;
    private final String path;

    @Nullable
    private final ObjectReader reader;

    JaxRsResponse(MethodMetadata metadata, ConjureRuntime runtime, Decoder decoder, ObjectMapper jsonMapper) {
        this.runtime = runtime;
        this.decoder = decoder;
        type = metadata.returnType();
        method = Request.HttpMethod.valueOf(metadata.template().method());
        path = metadata.template().path();
        Class<?> raw = TypeToken.of(type).getRawType();
        reader = raw == void.class
                        || raw == feign.Response.class
                        || raw == InputStream.class
                        || raw == Optional.class
                        || raw == com.google.common.base.Optional.class
                ? null
                : jsonMapper.readerFor(jsonMapper.constructType(type));
    }

    Object deserialize(Response response) {
        int code = response.code();
        if (type == feign.Response.class) {
            return rawResponse(response);
        }
        try (response) {
            if (code < 200 || code >= 300) {
                runtime.bodySerDe().emptyBodyDeserializer().deserialize(response);
                throw new UnknownRemoteException(code, "<unknown>");
            }
            if (type == void.class) {
                return null;
            }
            try {
                return decode(response);
            } catch (FeignException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new DecodeException(code, e.getMessage(), request(), e);
            }
        }
    }

    private Object decode(Response response) throws IOException {
        if (reader != null && response.code() == 200 && isJson(response)) {
            // Most responses can be deserialized without adapting or copying their headers.
            Object result = ConjureFeignJacksonDecoder.read(reader, response.body(), contentLength(response));
            if (result != null) {
                return result;
            }
            // Retain empty container and alias handling for null and empty JSON responses.
            return decoder.decode(responseBuilder(response).build(), type);
        }
        return decoder.decode(responseBuilder(response).body(new Body(response)).build(), type);
    }

    private static boolean isJson(Response response) {
        return response.getFirstHeader(HttpHeaders.CONTENT_TYPE)
                .orElse("application/json")
                .startsWith("application/json");
    }

    @Nullable
    private static Integer contentLength(Response response) {
        return response.getFirstHeader(HttpHeaders.CONTENT_LENGTH)
                .map(Ints::tryParse)
                .orElse(null);
    }

    private feign.Response rawResponse(Response response) {
        boolean stream = false;
        try {
            Body body = new Body(response);
            Integer length = body.length();
            if (length != null && length >= 0 && length <= MAX_BUFFER_SIZE) {
                // Bound the read even if the advertised length is incorrect. Leave larger responses to the caller.
                byte[] prefix = body.asInputStream().readNBytes(length + 1);
                if (prefix.length <= length) {
                    return responseBuilder(response).body(prefix).build();
                }
                body = new Body(
                        response, new SequenceInputStream(new ByteArrayInputStream(prefix), body.asInputStream()));
            }
            feign.Response result = responseBuilder(response).body(body).build();
            stream = true;
            return result;
        } catch (IOException e) {
            throw new DecodeException(response.code(), e.getMessage(), request(), e);
        } finally {
            if (!stream) {
                response.close();
            }
        }
    }

    private feign.Response.Builder responseBuilder(Response response) {
        return feign.Response.builder()
                .request(request())
                .status(response.code())
                .headers(Multimaps.asMap((Multimap<String, String>) response.headers()));
    }

    Request request() {
        // OpenFeign requires a request on every response. Use the template to avoid disclosing parameter values.
        return Request.create(method, "dialogue://feign" + path, Map.of(), Request.Body.empty(), null);
    }

    private record Body(Response response, InputStream input) implements feign.Response.Body {
        Body(Response response) {
            this(response, response.body());
        }

        @Override
        public Integer length() {
            return contentLength(response);
        }

        @Override
        public boolean isRepeatable() {
            return false;
        }

        @Override
        public InputStream asInputStream() {
            return input;
        }

        @Override
        public Reader asReader(Charset charset) {
            return new InputStreamReader(asInputStream(), charset);
        }

        @Override
        public void close() {
            response.close();
        }
    }
}
