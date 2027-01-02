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

import com.google.common.collect.Multimap;
import com.google.common.collect.Multimaps;
import com.google.common.net.HttpHeaders;
import com.google.common.primitives.Ints;
import com.palantir.dialogue.Response;
import feign.codec.DecodeException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import javax.annotation.Nullable;

/** Preserve the Feign 8 raw response contract only for methods that explicitly return it. */
final class LegacyFeignResponse {
    private static final int MAX_BUFFER_SIZE = 8192;

    private LegacyFeignResponse() {}

    /** @deprecated Return {@link Response} directly from raw JAX-RS endpoints. */
    @Deprecated
    static feign.Response adapt(Response response) {
        boolean stream = false;
        try {
            Map<String, Collection<String>> headers = Multimaps.asMap((Multimap<String, String>) response.headers());
            Integer length = response.getFirstHeader(HttpHeaders.CONTENT_LENGTH)
                    .map(Ints::tryParse)
                    .filter(value -> value >= 0)
                    .orElse(null);
            InputStream input = response.body();
            if (length != null && length <= MAX_BUFFER_SIZE) {
                // Probe one extra byte to avoid buffering an unbounded stream if the length is understated.
                byte[] prefix = input.readNBytes(length + 1);
                if (prefix.length <= length) {
                    return feign.Response.create(response.code(), null, headers, prefix);
                }
                input = new SequenceInputStream(new ByteArrayInputStream(prefix), input);
                length = null;
            }
            feign.Response result =
                    feign.Response.create(response.code(), null, headers, new Body(response, input, length));
            stream = true;
            return result;
        } catch (IOException e) {
            throw new DecodeException("Failed to read JAX-RS response", e);
        } finally {
            if (!stream) {
                response.close();
            }
        }
    }

    private record Body(
            Response response, InputStream input, @Nullable Integer length) implements feign.Response.Body {
        @Override
        public boolean isRepeatable() {
            return false;
        }

        @Override
        public InputStream asInputStream() {
            return input;
        }

        @Override
        public Reader asReader() {
            return new InputStreamReader(input, StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            response.close();
        }
    }
}
