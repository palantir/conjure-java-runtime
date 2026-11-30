/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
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

import com.palantir.dialogue.EndpointChannel;

/** A compiled endpoint: argument binding, transport, and response handling for one service method. */
final class EndpointInvocation {
    private static final long MAX_RESPONSE_BUFFER_SIZE = 8192L;

    private final MethodMetadata metadata;
    private final RequestBinder bindArguments;
    private final DialogueJaxRsClient client;
    private final EndpointChannel endpoint;
    private final Decoder decoder;
    private final ErrorDecoder errorDecoder;

    EndpointInvocation(
            MethodMetadata metadata,
            RequestBinder bindArguments,
            DialogueJaxRsClient client,
            EndpointChannel endpoint,
            Decoder decoder,
            ErrorDecoder errorDecoder) {
        this.metadata = metadata;
        this.bindArguments = bindArguments;
        this.client = client;
        this.endpoint = endpoint;
        this.decoder = decoder;
        this.errorDecoder = errorDecoder;
    }

    Object invoke(Object[] args) throws Exception {
        Request request = bindArguments.bind(args);
        Response response = client.execute(endpoint, request);
        boolean shouldClose = true;
        try {
            if (Response.class == metadata.returnType()) {
                if (response.body() == null) {
                    return response;
                }
                if (response.body().length() == null || response.body().length() > MAX_RESPONSE_BUFFER_SIZE) {
                    shouldClose = false;
                    return response;
                }
                byte[] bodyData = Util.toByteArray(response.body().asInputStream());
                return Response.create(response.status(), response.headers(), bodyData);
            }
            if (response.status() >= 200 && response.status() < 300) {
                return void.class == metadata.returnType() ? null : decoder.decode(response, metadata.returnType());
            }
            throw errorDecoder.decode(response);
        } finally {
            if (shouldClose) {
                Util.ensureClosed(response.body());
            }
        }
    }
}
