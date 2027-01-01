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

import com.codahale.metrics.Meter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.reflect.AbstractInvocationHandler;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.palantir.conjure.java.client.jaxrs.FeignClientMetrics.DangerousBuffering_Direction;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Clients;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.Deserializer;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Response;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.exceptions.SafeUncheckedIoException;
import com.palantir.tritium.metrics.registry.SharedTaggedMetricRegistries;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Bind each JAX-RS method to one Dialogue endpoint when creating the proxy. */
final class DialogueJaxRsClient extends AbstractInvocationHandler {
    private final Class<?> service;
    private final Channel channel;
    private final Clients clients;
    private final Map<Method, Binding> methods = new HashMap<>();

    DialogueJaxRsClient(
            Class<?> service,
            Channel channel,
            ConjureRuntime runtime,
            @Safe String clientName,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        this.service = service;
        this.channel = channel;
        this.clients = runtime.clients();
        JaxRsContract contract = new JaxRsContract(service);
        @SuppressWarnings("deprecation") // Retain the existing buffering meters.
        FeignClientMetrics metrics = FeignClientMetrics.of(SharedTaggedMetricRegistries.getSingleton());
        Meter requestBuffering = metrics.dangerousBuffering()
                .client(clientName)
                .direction(DangerousBuffering_Direction.REQUEST)
                .build();
        Meter responseBuffering = metrics.dangerousBuffering()
                .client(clientName)
                .direction(DangerousBuffering_Direction.RESPONSE)
                .build();
        for (Method method : service.getMethods()) {
            if (!Modifier.isAbstract(method.getModifiers()) || method.isSynthetic()) {
                continue;
            }
            JaxRsEndpoint endpoint = new JaxRsEndpoint(contract, method, jsonMapper, cborMapper, requestBuffering);
            JaxRsResponse response = new JaxRsResponse(
                    contract.resolve(method.getGenericReturnType()),
                    runtime,
                    jsonMapper,
                    cborMapper,
                    responseBuffering);
            methods.put(method, new Binding(endpoint, clients.bind(channel, endpoint), response));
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
                throw new SafeUncheckedIoException("I/O error executing JAX-RS request", cause);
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
