/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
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

package com.palantir.conjure.java.client.jaxrs.feignimpl;

import com.palantir.conjure.java.client.jaxrs.internal.BinaryBodyBuffer;
import com.palantir.logsafe.Safe;
import feign.FeignException;
import feign.Response;
import feign.codec.Decoder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

/** If the return type is InputStream, return it, otherwise delegate to provided decoder. */
public final class InputStreamDelegateDecoder implements Decoder {
    private final Decoder delegate;
    private final BinaryBodyBuffer buffer;

    /** @deprecated Use {@code JaxRsClient.create} to decode responses without Feign. */
    @Deprecated
    public InputStreamDelegateDecoder(Decoder delegate) {
        this("unknown", delegate);
    }

    /** @deprecated Use {@code JaxRsClient.create} to decode responses without Feign. */
    @Deprecated
    public InputStreamDelegateDecoder(@Safe String clientNameForLogging, Decoder delegate) {
        this.delegate = delegate;
        this.buffer = BinaryBodyBuffer.response(clientNameForLogging);
    }

    /** @deprecated Use {@code JaxRsClient.create} to decode responses without Feign. */
    @Override
    @Deprecated
    public Object decode(Response response, Type type) throws IOException, FeignException {
        if (type.equals(InputStream.class)) {
            try (InputStream input = response.body() == null
                    ? InputStream.nullInputStream()
                    : response.body().asInputStream()) {
                return new ByteArrayInputStream(buffer.read(input));
            }
        } else {
            return delegate.decode(response, type);
        }
    }
}
