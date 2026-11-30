/*
 * (c) Copyright 2017 Palantir Technologies Inc. All rights reserved.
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
import com.palantir.conjure.java.annotations.JaxRsClient;
import com.palantir.conjure.java.annotations.JaxRsServer;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.conjure.java.okhttp.HostEventsSink;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.core.DialogueChannel;
import com.palantir.dialogue.hc5.ApacheHttpClientChannels;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Not meant to be implemented outside of this library. */
abstract class AbstractJaxRsClientBuilder {

    private static final ConjureRuntime RUNTIME =
            DefaultConjureRuntime.builder().build();
    private final ClientConfiguration config;

    private HostEventsSink hostEventsSink;

    AbstractJaxRsClientBuilder(ClientConfiguration config) {
        Preconditions.checkArgument(!config.uris().isEmpty(), "Must provide at least one service URI");
        this.config = config;
    }

    abstract ObjectMapper getObjectMapper();

    abstract ObjectMapper getCborObjectMapper();

    /** Set the host metrics registry to use when constructing the OkHttp client. */
    final AbstractJaxRsClientBuilder hostEventsSink(HostEventsSink newHostEventsSink) {
        Preconditions.checkNotNull(newHostEventsSink, "hostEventsSink can't be null");
        hostEventsSink = newHostEventsSink;
        return this;
    }

    final <T> T build(Class<T> serviceClass, UserAgent userAgent) {
        ClientConfiguration hydratedConfiguration = ClientConfiguration.builder()
                .from(config)
                .userAgent(Preconditions.checkNotNull(userAgent, "userAgent must be set"))
                .hostEventsSink(Preconditions.checkNotNull(hostEventsSink, "hostEventsSink must be set"))
                .build();
        String name = "JaxRsClient-" + serviceClass.getSimpleName();
        ApacheHttpClientChannels.CloseableClient client =
                ApacheHttpClientChannels.createCloseableHttpClient(hydratedConfiguration, name);
        @SuppressWarnings("for-rollout:deprecation")
        Channel channel = DialogueChannel.builder()
                .channelName(name)
                .channelFactory(uri -> ApacheHttpClientChannels.createSingleUri(uri, client))
                .clientConfiguration(hydratedConfiguration)
                .buildNonLiveReloading();

        return create(name, serviceClass, channel, RUNTIME, getObjectMapper(), getCborObjectMapper());
    }

    @SuppressWarnings({"ProxyNonConstantType", "ReferenceEquality"})
    static <T> T create(
            @Safe String clientNameForLogging,
            Class<T> serviceClass,
            Channel channel,
            ConjureRuntime runtime,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        verifyClientUsageAnnotations(serviceClass);

        Contract contract = createContract();
        Encoder encoder = createEncoder(clientNameForLogging, jsonMapper, cborMapper);
        Decoder decoder = createDecoder(clientNameForLogging, jsonMapper, cborMapper);
        ErrorDecoder errorDecoder = new DialogueJaxRsClient.RemoteExceptionDecoder(runtime);
        DialogueJaxRsClient client = new DialogueJaxRsClient(serviceClass, channel, runtime);
        List<MethodMetadata> metadata = contract.parseAndValidateMetadata(serviceClass);

        Map<Method, EndpointInvocation> methodHandlers = new LinkedHashMap<>();
        for (MethodMetadata md : metadata) {
            EndpointChannel endpoint = client.bind(md);
            methodHandlers.put(
                    md.method(),
                    new EndpointInvocation(
                            md, new RequestBinder(md, encoder), client, endpoint, decoder, errorDecoder));
        }

        InvocationHandler handler = (proxy, method, args) -> {
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> serviceClass.getName() + " client";
                    default -> throw new IllegalStateException("Unexpected Object method: " + method);
                };
            }
            return methodHandlers.get(method).invoke(args);
        };
        T proxy = (T) Proxy.newProxyInstance(serviceClass.getClassLoader(), new Class<?>[] {serviceClass}, handler);

        return proxy;
    }

    private static Contract createContract() {
        return new Java8OptionalAwareContract(new GuavaOptionalAwareContract(new JaxRsContract()));
    }

    private static Decoder createDecoder(
            @Safe String clientNameForLogging, ObjectMapper jsonMapper, ObjectMapper cborMapper) {
        Decoder decoder = new JacksonDecoder(jsonMapper);
        decoder = new CborDelegateDecoder(cborMapper, decoder);
        decoder = new TextDelegateDecoder(decoder);
        decoder = new InputStreamDelegateDecoder(clientNameForLogging, decoder);
        decoder = new EmptyContainerDecoder(jsonMapper, decoder);
        decoder = new GuavaOptionalAwareDecoder(decoder);
        decoder = new Java8OptionalAwareDecoder(decoder);
        decoder = new NeverReturnNullDecoder(decoder);
        return decoder;
    }

    private static Encoder createEncoder(
            @Safe String clientNameForLogging, ObjectMapper jsonMapper, ObjectMapper cborMapper) {
        Encoder encoder = new JacksonEncoder(jsonMapper);
        encoder = new CborDelegateEncoder(cborMapper, encoder);
        encoder = new TextDelegateEncoder(encoder);
        encoder = new InputStreamDelegateEncoder(clientNameForLogging, encoder);
        return encoder;
    }

    private static void verifyClientUsageAnnotations(Class<?> serviceClass) {
        if (serviceClass.getAnnotation(JaxRsClient.class) == null
                && serviceClass.getAnnotation(JaxRsServer.class) != null) {
            throw new SafeIllegalArgumentException(
                    "Service class should not be used as a client because it is annotated with \"@JaxRsServer\" and "
                            + "should only used as a server resource",
                    SafeArg.of("serviceClass", serviceClass));
        }
    }
}
