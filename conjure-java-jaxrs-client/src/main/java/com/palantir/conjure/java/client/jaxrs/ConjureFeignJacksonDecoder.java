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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import feign.Response;
import feign.codec.Decoder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Type;
import javax.annotation.Nullable;

final class ConjureFeignJacksonDecoder implements Decoder {
    private final ObjectMapper mapper;

    ConjureFeignJacksonDecoder(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Object decode(Response response, Type type) throws IOException {
        if (response.body() == null || response.status() == 204) {
            return null;
        }
        return read(
                mapper.readerFor(mapper.constructType(type)),
                response.body().asInputStream(),
                response.body().length());
    }

    @Nullable
    static Object read(ObjectReader reader, InputStream input, @Nullable Integer length) throws IOException {
        // Leave empty responses to EmptyContainerDecoder and NeverReturnNullDecoder.
        try (JsonParser parser = parser(reader, input, length)) {
            return parser.nextToken() == null ? null : reader.readValue(parser);
        }
    }

    private static JsonParser parser(ObjectReader reader, InputStream input, @Nullable Integer length)
            throws IOException {
        // Jackson can skip the 8 KiB InputStreamReader buffer for small byte arrays.
        if (length != null && length >= 0 && length <= 8192) {
            byte[] bytes = new byte[length + 1];
            int read = input.readNBytes(bytes, 0, bytes.length);
            if (read <= length) {
                return reader.createParser(bytes, 0, read);
            }
            // A custom channel can understate the content length. Replay the prefix without truncating the payload.
            return reader.createParser(new SequenceInputStream(new ByteArrayInputStream(bytes), input));
        }
        return reader.createParser(input);
    }
}
