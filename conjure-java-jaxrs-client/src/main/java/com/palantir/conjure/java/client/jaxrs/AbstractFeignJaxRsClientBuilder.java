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
import com.google.common.collect.Iterables;
import com.palantir.conjure.java.annotations.JaxRsClient;
import com.palantir.conjure.java.annotations.JaxRsServer;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.jaxrs.feignimpl.CborDelegateDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.CborDelegateEncoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.EmptyContainerDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.GuavaOptionalAwareContract;
import com.palantir.conjure.java.client.jaxrs.feignimpl.GuavaOptionalAwareDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.InputStreamDelegateDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.InputStreamDelegateEncoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.Java8OptionalAwareContract;
import com.palantir.conjure.java.client.jaxrs.feignimpl.Java8OptionalAwareDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.NeverReturnNullDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.SlashEncodingContract;
import com.palantir.conjure.java.client.jaxrs.feignimpl.TextDelegateDecoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.TextDelegateEncoder;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.conjure.java.okhttp.HostEventsSink;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.core.DialogueChannel;
import com.palantir.dialogue.hc5.ApacheHttpClientChannels;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import feign.Contract;
import feign.DefaultInvocationHandlerFactory;
import feign.Feign;
import feign.InvocationHandlerFactory.MethodHandler;
import feign.Logger;
import feign.MethodMetadata;
import feign.Param;
import feign.Request;
import feign.RequestTemplate;
import feign.RetryPolicy;
import feign.StandardEmptyQueryValueStrategy;
import feign.Target;
import feign.codec.Decoder;
import feign.codec.Encoder;
import feign.template.UriUtils;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Not meant to be implemented outside of this library. */
abstract class AbstractFeignJaxRsClientBuilder {

    private static final ConjureRuntime RUNTIME =
            DefaultConjureRuntime.builder().build();
    private final ClientConfiguration config;

    private HostEventsSink hostEventsSink;

    AbstractFeignJaxRsClientBuilder(ClientConfiguration config) {
        Preconditions.checkArgument(!config.uris().isEmpty(), "Must provide at least one service URI");
        this.config = config;
    }

    protected abstract ObjectMapper getObjectMapper();

    protected abstract ObjectMapper getCborObjectMapper();

    /** Set the host metrics registry to use when constructing the OkHttp client. */
    final AbstractFeignJaxRsClientBuilder hostEventsSink(HostEventsSink newHostEventsSink) {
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

    static <T> T create(
            @Safe String clientNameForLogging,
            Class<T> serviceClass,
            Channel channel,
            ConjureRuntime runtime,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        verifyClientUsageAnnotations(serviceClass);
        return Feign.builder()
                .contract(createContract())
                .invocationHandlerFactory((target, dispatch) -> {
                    dispatch.replaceAll(AbstractFeignJaxRsClientBuilder::omitEmptyQueryCollections);
                    return new DefaultInvocationHandlerFactory().create(target, dispatch);
                })
                .encoder(createEncoder(clientNameForLogging, jsonMapper, cborMapper))
                .decoder(createDecoder(clientNameForLogging, jsonMapper, cborMapper))
                .errorDecoder(new DialogueFeignClient.RemoteExceptionDecoder(runtime))
                .client(new DialogueFeignClient(serviceClass, channel, runtime, FeignDialogueTarget.BASE_URL))
                .logLevel(Logger.Level.NONE) // we use Dialogue for logging. (note that NONE is the default)
                .emptyQueryValueStrategy(StandardEmptyQueryValueStrategy.KEEP)
                .decodeSlashInHeadersAndBody(false)
                .retryPolicy(RetryPolicy.never()) // use dialogue retry mechanism only
                .target(new FeignDialogueTarget<>(serviceClass, channel));
    }

    /**
     * Exists to fix equality computation between Feign client instances, which only compare the serviceClass and
     * target. However, there's a great deal of other configuration, and we handle failover/retries in Dialogue
     * which makes every client appear to use the same URL.
     */
    private static final class FeignDialogueTarget<T> implements Target<T> {
        // OpenFeign requires an HTTP(S) target. Dialogue selects the actual host.
        private static final String BASE_URL = "https://feign.invalid";

        private final Class<T> serviceClass;
        private final Target<T> delegate;
        // For equality checks
        private final Channel channel;

        FeignDialogueTarget(Class<T> serviceClass, Channel channel) {
            this.serviceClass = serviceClass;
            this.channel = channel;
            this.delegate = new HardCodedTarget<>(serviceClass, BASE_URL);
        }

        @Override
        public Class<T> type() {
            return serviceClass;
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public String url() {
            return delegate.url();
        }

        @Override
        public Request apply(RequestTemplate input) {
            return delegate.apply(input);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (other == null || getClass() != other.getClass()) {
                return false;
            }
            FeignDialogueTarget<?> that = (FeignDialogueTarget<?>) other;
            return serviceClass.equals(that.serviceClass)
                    && delegate.equals(that.delegate)
                    && channel.equals(that.channel);
        }

        @Override
        public int hashCode() {
            return Objects.hash(serviceClass, delegate, channel);
        }
    }

    // OpenFeign otherwise renders both an empty collection and a singleton empty string as "?name=".
    private static MethodHandler omitEmptyQueryCollections(Method method, MethodHandler handler) {
        if (method.isDefault()) {
            return handler;
        }
        MethodHandler result = handler;
        Annotation[][] annotations = method.getParameterAnnotations();
        for (int i = 0; i < annotations.length; i++) {
            for (Annotation annotation : annotations[i]) {
                if (JaxRsJakartaCompatibility.Annotations.QUERY_PARAM.matches(annotation.annotationType())
                        && Iterable.class.isAssignableFrom(method.getParameterTypes()[i])) {
                    int index = i;
                    MethodHandler delegate = result;
                    result = args -> {
                        if (args[index] instanceof Iterable<?> values && Iterables.isEmpty(values)) {
                            args[index] = null;
                        }
                        return delegate.invoke(args);
                    };
                }
            }
        }
        return result;
    }

    private static Contract createContract() {
        Contract contract = new CompatibleJaxRsContract();
        contract = new GuavaOptionalAwareContract(contract);
        contract = new Java8OptionalAwareContract(contract);
        Contract delegate = new SlashEncodingContract(contract);
        return targetType -> {
            List<MethodMetadata> methods = delegate.parseAndValidateMetadata(targetType);
            methods.forEach(AbstractFeignJaxRsClientBuilder::configureExpanders);
            return methods;
        };
    }

    private static void configureExpanders(MethodMetadata metadata) {
        Map<Integer, Param.Expander> expanders = new HashMap<>();
        metadata.indexToExpanderClass().forEach((index, expanderClass) -> {
            try {
                expanders.put(index, expanderClass.getConstructor().newInstance());
            } catch (ReflectiveOperationException e) {
                throw new SafeIllegalStateException("Failed to instantiate parameter expander", e);
            }
        });

        Annotation[][] annotations = metadata.method().getParameterAnnotations();
        for (int i = 0; i < annotations.length; i++) {
            for (Annotation annotation : annotations[i]) {
                if (JaxRsJakartaCompatibility.Annotations.PATH_PARAM.matches(annotation.annotationType())
                        || JaxRsJakartaCompatibility.Annotations.QUERY_PARAM.matches(annotation.annotationType())) {
                    Param.Expander delegate = expanders.getOrDefault(i, Object::toString);
                    expanders.put(i, value -> escapePercents(delegate.expand(value)));
                }
            }
        }
        metadata.indexToExpander(expanders);
    }

    private static String escapePercents(String value) {
        // OpenFeign treats e.g. "%2F" as pre-encoded. JAX-RS parameters are always literal.
        return value != null && value.indexOf('%') >= 0 && UriUtils.isEncoded(value, StandardCharsets.UTF_8)
                ? value.replace("%", "%25")
                : value;
    }

    private static Decoder createDecoder(
            @Safe String clientNameForLogging, ObjectMapper jsonMapper, ObjectMapper cborMapper) {
        Decoder decoder = new ConjureFeignJacksonDecoder(jsonMapper);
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
        Encoder encoder = new ConjureFeignJacksonEncoder(jsonMapper);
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
