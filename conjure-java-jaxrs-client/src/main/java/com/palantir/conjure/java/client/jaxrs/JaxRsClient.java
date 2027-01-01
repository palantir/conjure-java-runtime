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
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.cbor.databind.CBORMapper;
import com.google.common.reflect.Reflection;
import com.palantir.conjure.java.annotations.JaxRsServer;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.conjure.java.ext.refresh.Refreshable;
import com.palantir.conjure.java.ext.refresh.RefreshableProxyInvocationHandler;
import com.palantir.conjure.java.okhttp.HostEventsSink;
import com.palantir.conjure.java.serialization.ObjectMappers;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.core.DialogueChannel;
import com.palantir.dialogue.hc5.ApacheHttpClientChannels;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;

/** Static factory methods for creating JAX-RS HTTP proxies. */
public final class JaxRsClient {

    private static final ConjureRuntime RUNTIME =
            DefaultConjureRuntime.builder().build();
    private static final JsonMapper JSON_MAPPER = ObjectMappers.newClientJsonMapper();
    private static final CBORMapper CBOR_MAPPER = ObjectMappers.newClientCborMapper();

    private JaxRsClient() {}

    /**
     * Creates a {@code T client} for the given service configuration. The HTTP {@code User-Agent} header of every
     * request is set to the given non-empty {@code userAgent} string.
     */
    public static <T> T create(
            Class<T> serviceClass, UserAgent userAgent, HostEventsSink hostEventsSink, ClientConfiguration config) {
        return create(serviceClass, userAgent, hostEventsSink, config, JSON_MAPPER, CBOR_MAPPER);
    }

    /**
     * Similar to {@link #create(Class, UserAgent, HostEventsSink, ClientConfiguration)}, but creates a mutable client
     * that updates its configuration transparently whenever the given {@link Refreshable refreshable}
     * {@link ClientConfiguration} changes.
     *
     * @deprecated Prefer com.palantir.refreshable:refreshable from https://github.com/palantir/refreshable as it has
     * much better protection against memory leaks.
     */
    @Deprecated
    @SuppressWarnings("ProxyNonConstantType")
    public static <T> T create(
            Class<T> serviceClass,
            UserAgent userAgent,
            HostEventsSink hostEventsSink,
            Refreshable<ClientConfiguration> config) {
        return Reflection.newProxy(
                serviceClass,
                RefreshableProxyInvocationHandler.create(
                        config,
                        serviceConfiguration -> create(serviceClass, userAgent, hostEventsSink, serviceConfiguration)));
    }

    /**
     * Creates a {@code T client} for the given dialogue {@link Channel}.
     */
    public static <T> T create(Class<T> serviceClass, Channel channel, ConjureRuntime runtime) {
        Preconditions.checkNotNull(channel, "Channel is required");
        Preconditions.checkNotNull(serviceClass, "JAX-RS interface is required");
        Preconditions.checkNotNull(runtime, "ConjureRuntime is required");
        return create(
                "JaxRsClient-" + serviceClass.getSimpleName(),
                serviceClass,
                channel,
                runtime,
                JSON_MAPPER,
                CBOR_MAPPER);
    }

    static <T> T create(
            Class<T> serviceClass,
            UserAgent userAgent,
            HostEventsSink hostEventsSink,
            ClientConfiguration config,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        Preconditions.checkArgument(!config.uris().isEmpty(), "Must provide at least one service URI");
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

        return create(name, serviceClass, channel, RUNTIME, jsonMapper, cborMapper);
    }

    @SuppressWarnings("ProxyNonConstantType")
    private static <T> T create(
            @Safe String clientName,
            Class<T> serviceClass,
            Channel channel,
            ConjureRuntime runtime,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        if (serviceClass.getAnnotation(com.palantir.conjure.java.annotations.JaxRsClient.class) == null
                && serviceClass.getAnnotation(JaxRsServer.class) != null) {
            throw new SafeIllegalArgumentException(
                    "Service class should not be used as a client because it is annotated with \"@JaxRsServer\" and "
                            + "should only be used as a server resource",
                    SafeArg.of("serviceClass", serviceClass));
        }
        return Reflection.newProxy(
                serviceClass,
                new DialogueJaxRsClient(serviceClass, channel, runtime, clientName, jsonMapper, cborMapper));
    }
}
