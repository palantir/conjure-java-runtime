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
import com.google.common.reflect.AbstractInvocationHandler;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Clients;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.Deserializer;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Response;
import feign.Contract;
import feign.MethodMetadata;
import feign.RetryableException;
import feign.codec.Decoder;
import feign.codec.Encoder;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Bind one Dialogue endpoint per method, without a Feign proxy, HTTP layer or retry loop. */
final class DialogueJaxRsClient extends AbstractInvocationHandler {
    private final Class<?> service;
    private final Channel channel;
    private final Clients clients;
    private final Map<Method, Binding> methods = new HashMap<>();

    DialogueJaxRsClient(
            Class<?> service,
            Channel channel,
            ConjureRuntime runtime,
            Contract contract,
            Encoder encoder,
            Decoder decoder,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        this.service = service;
        this.channel = channel;
        this.clients = runtime.clients();
        for (MethodMetadata method : contract.parseAndValidateMetadata(service)) {
            JaxRsEndpoint endpoint = new JaxRsEndpoint(method, encoder, jsonMapper, cborMapper);
            methods.put(
                    method.method(),
                    new Binding(
                            endpoint,
                            clients.bind(channel, endpoint),
                            new JaxRsResponse(method, runtime, decoder, jsonMapper)));
        }
    }

    @Override
    protected Object handleInvocation(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.isDefault()) {
            if (method.canAccess(proxy)) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            // invokeDefault checks the caller's access to the declaring interface, which can be package-private.
            Class<?> owner = method.getDeclaringClass();
            return MethodHandles.privateLookupIn(owner, MethodHandles.lookup())
                    .unreflectSpecial(method, owner)
                    .bindTo(proxy)
                    .invokeWithArguments(args);
        }
        Binding binding = methods.get(method);
        Response response;
        try {
            response =
                    clients.callBlocking(binding.channel(), binding.endpoint().request(args), RawResponse.INSTANCE);
        } catch (UncheckedExecutionException e) {
            if (e.getCause() instanceof IOException cause) {
                feign.Request request = binding.response().request();
                throw new RetryableException(-1, "I/O error executing request", request.httpMethod(), cause, request);
            }
            throw e;
        }
        // Decode on the caller thread. An asynchronous channel may complete on an I/O thread.
        return binding.response().deserialize(response);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DialogueJaxRsClient that
                && service.equals(that.service)
                && channel.equals(that.channel);
    }

    @Override
    public int hashCode() {
        return Objects.hash(service, channel);
    }

    @Override
    public String toString() {
        return "JaxRsClient{" + service.getName() + '}';
    }

    private enum RawResponse implements Deserializer<Response> {
        INSTANCE;

        @Override
        public Response deserialize(Response response) {
            return response;
        }

        @Override
        public Optional<String> accepts() {
            return Optional.empty();
        }
    }

    private record Binding(JaxRsEndpoint endpoint, EndpointChannel channel, JaxRsResponse response) {}
}
