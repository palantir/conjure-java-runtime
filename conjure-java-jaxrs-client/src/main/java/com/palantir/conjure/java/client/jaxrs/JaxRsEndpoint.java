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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.base.Splitter;
import com.google.common.collect.Iterables;
import com.google.common.collect.ListMultimap;
import com.google.common.net.HttpHeaders;
import com.palantir.conjure.java.client.jaxrs.JaxRsJakartaCompatibility.Annotations;
import com.palantir.conjure.java.client.jaxrs.feignimpl.CborDelegateEncoder;
import com.palantir.conjure.java.client.jaxrs.feignimpl.EndpointNameHeaderEnrichmentContract;
import com.palantir.conjure.java.client.jaxrs.feignimpl.MethodHeaderEnrichmentContract;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.UrlBuilder;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import feign.MethodMetadata;
import feign.Param.Expander;
import feign.RequestTemplate;
import feign.codec.EncodeException;
import feign.codec.Encoder;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Parameter;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Compile the JAX-RS contract once. Dialogue receives unescaped values and encodes them exactly once. */
final class JaxRsEndpoint implements Endpoint {
    private static final Pattern VARIABLE = Pattern.compile("\\{([^}]+)\\}");
    private final String serviceName;
    private final String version;
    private final String endpointName;
    private final HttpMethod httpMethod;
    private final ParameterWriter[] writers;
    private final UrlWriter[] urlWriters;

    JaxRsEndpoint(MethodMetadata metadata, Encoder encoder, ObjectMapper jsonMapper, ObjectMapper cborMapper) {
        Class<?> service = metadata.targetType();
        serviceName = service.getSimpleName();
        version = Optional.ofNullable(service.getPackage().getImplementationVersion())
                .orElse("0.0.0");
        endpointName = metadata.method().getName();
        httpMethod = HttpMethod.valueOf(metadata.template().method());

        List<ParameterWriter> params = new ArrayList<>();
        List<UrlWriter> url = new ArrayList<>();
        String path = metadata.template().path();
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (!path.isEmpty()) {
            for (String segment : Splitter.on('/').split(path)) {
                url.add(segmentWriter(segment));
            }
        }

        String accept = firstHeader(metadata, HttpHeaders.ACCEPT, "");
        if (!accept.isEmpty() && !accept.startsWith("{")) {
            params.add((_args, builder) -> builder.putHeaderParams(HttpHeaders.ACCEPT, accept));
        }
        Map<String, Integer> form = addParameters(metadata, params, url);
        if (metadata.bodyIndex() != null || !form.isEmpty()) {
            params.add(bodyWriter(metadata, form, encoder, jsonMapper, cborMapper));
        }
        this.writers = params.toArray(ParameterWriter[]::new);
        this.urlWriters = url.toArray(UrlWriter[]::new);
    }

    private static Map<String, Integer> addParameters(
            MethodMetadata metadata, List<ParameterWriter> params, List<UrlWriter> url) {
        Parameter[] parameters = metadata.method().getParameters();
        Map<String, Integer> form = new LinkedHashMap<>();
        metadata.indexToName().forEach((index, names) -> {
            Parameter parameter = parameters[index];
            String name = Iterables.getOnlyElement(names);
            Expander expander = expander(metadata, index);
            if (Annotations.PATH_PARAM.getAnnotation(parameter) != null) {
                params.add((args, builder) -> builder.putPathParams(
                        name,
                        Preconditions.checkNotNull(args[index], "Missing path parameter")
                                .toString()));
            } else if (Annotations.QUERY_PARAM.getAnnotation(parameter) != null) {
                // Preserve the renderPath contract for custom channels. Keep query and path names distinct.
                String key = "?" + index;
                params.add((args, builder) -> writeQuery(builder, key, args[index], expander));
                url.add((values, builder) -> {
                    for (String value : values.get(key)) {
                        builder.queryParam(name, value);
                    }
                });
            } else if (Annotations.HEADER_PARAM.getAnnotation(parameter) != null) {
                if (includeHeader(name)) {
                    params.add((args, builder) -> {
                        if (args[index] != null) {
                            builder.putHeaderParams(name, expander.expand(args[index]));
                        }
                    });
                }
            } else if (Annotations.FORM_PARAM.getAnnotation(parameter) != null) {
                form.put(name, index);
            }
        });
        return form;
    }

    private static ParameterWriter bodyWriter(
            MethodMetadata metadata,
            Map<String, Integer> form,
            Encoder encoder,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper) {
        String contentType = firstHeader(metadata, HttpHeaders.CONTENT_TYPE, "application/json");
        if (contentType.startsWith("{")) {
            int headerIndex = metadata.indexToName().entrySet().stream()
                    .filter(entry -> entry.getValue().stream().anyMatch(HttpHeaders.CONTENT_TYPE::equalsIgnoreCase))
                    .findFirst()
                    .orElseThrow()
                    .getKey();
            Expander expander = expander(metadata, headerIndex);
            return (args, builder) -> {
                Object value = args[headerIndex];
                String header = value == null ? null : expander.expand(value);
                encode(
                        metadata,
                        form,
                        encoder,
                        header == null || header.isEmpty() ? "application/json" : header,
                        args,
                        builder);
            };
        }
        if (!form.isEmpty() || contentType.equals("text/plain") || metadata.bodyType() == InputStream.class) {
            return (args, builder) -> encode(metadata, form, encoder, contentType, args, builder);
        }
        ObjectMapper mapper = CborDelegateEncoder.MIME_TYPE.equals(contentType) ? cborMapper : jsonMapper;
        ObjectWriter writer = mapper.writerFor(mapper.constructType(metadata.bodyType()));
        int index = metadata.bodyIndex();
        return (args, builder) -> {
            try {
                Object value = Preconditions.checkNotNull(args[index], "Body parameter must not be null");
                builder.body(new ByteArrayRequestBody(writer.writeValueAsBytes(value), contentType));
            } catch (JsonProcessingException e) {
                throw new EncodeException(e.getMessage(), e);
            }
        };
    }

    private static void encode(
            MethodMetadata metadata,
            Map<String, Integer> form,
            Encoder encoder,
            String contentType,
            Object[] args,
            Request.Builder builder) {
        // The original encoder selects the format before any dynamic Content-Type header is resolved.
        RequestTemplate template = new RequestTemplate()
                .header(HttpHeaders.CONTENT_TYPE, firstHeader(metadata, HttpHeaders.CONTENT_TYPE, "application/json"));
        if (form.isEmpty()) {
            Object body = Preconditions.checkNotNull(args[metadata.bodyIndex()], "Body parameter must not be null");
            encoder.encode(body, metadata.bodyType(), template);
        } else {
            Map<String, Object> values = new LinkedHashMap<>();
            form.forEach((name, index) -> {
                if (args[index] != null) {
                    values.put(name, args[index]);
                }
            });
            encoder.encode(values, Encoder.MAP_STRING_WILDCARD, template);
        }
        builder.body(new ByteArrayRequestBody(template.body(), contentType));
    }

    Request request(Object[] args) {
        Request.Builder builder = Request.builder();
        for (ParameterWriter writer : writers) {
            writer.write(args, builder);
        }
        return builder.build();
    }

    @Override
    public void renderPath(ListMultimap<String, String> params, UrlBuilder url) {
        for (UrlWriter writer : urlWriters) {
            writer.write(params, url);
        }
    }

    private static UrlWriter segmentWriter(String segment) {
        Matcher variable = VARIABLE.matcher(segment);
        if (variable.matches()) {
            String name = variable.group(1);
            return (params, url) -> url.pathSegment(Iterables.getOnlyElement(params.get(name)));
        }
        if (!segment.contains("{")) {
            String decoded = URLDecoder.decode(segment, StandardCharsets.UTF_8);
            return (_params, url) -> url.pathSegment(decoded);
        }
        List<SegmentPart> parts = new ArrayList<>();
        int offset = 0;
        while (variable.find()) {
            String prefix = URLDecoder.decode(segment.substring(offset, variable.start()), StandardCharsets.UTF_8);
            String name = variable.group(1);
            parts.add((params, builder) -> builder.append(prefix).append(Iterables.getOnlyElement(params.get(name))));
            offset = variable.end();
        }
        String suffix = URLDecoder.decode(segment.substring(offset), StandardCharsets.UTF_8);
        return (params, url) -> {
            StringBuilder builder = new StringBuilder();
            for (SegmentPart part : parts) {
                part.append(params, builder);
            }
            url.pathSegment(builder.append(suffix).toString());
        };
    }

    private static String firstHeader(MethodMetadata metadata, String name, String fallback) {
        return Iterables.getFirst(metadata.template().headers().getOrDefault(name, List.of()), fallback);
    }

    private static boolean includeHeader(String name) {
        return !HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)
                && !HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)
                && !MethodHeaderEnrichmentContract.METHOD_HEADER.equalsIgnoreCase(name)
                && !EndpointNameHeaderEnrichmentContract.ENDPOINT_NAME_HEADER.equalsIgnoreCase(name);
    }

    private static Expander expander(MethodMetadata metadata, int index) {
        Class<? extends Expander> type = metadata.indexToExpanderClass().get(index);
        if (type == null) {
            return Object::toString;
        }
        try {
            return type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new SafeIllegalStateException("Failed to instantiate parameter expander", e);
        }
    }

    private static void writeQuery(Request.Builder builder, String key, Object value, Expander expander) {
        if (value instanceof Iterable<?> values) {
            for (Object element : values) {
                if (element != null) {
                    builder.putPathParams(key, expander.expand(element));
                }
            }
        } else if (value != null) {
            String expanded = expander.expand(value);
            if (expanded != null) {
                builder.putPathParams(key, expanded);
            }
        }
    }

    @Override
    public HttpMethod httpMethod() {
        return httpMethod;
    }

    @Override
    public String serviceName() {
        return serviceName;
    }

    @Override
    public String endpointName() {
        return endpointName;
    }

    @Override
    public String version() {
        return version;
    }

    private interface ParameterWriter {
        void write(Object[] args, Request.Builder builder);
    }

    private interface SegmentPart {
        void append(ListMultimap<String, String> params, StringBuilder builder);
    }

    private interface UrlWriter {
        void write(ListMultimap<String, String> params, UrlBuilder url);
    }

    private static final class ByteArrayRequestBody implements RequestBody {
        private final byte[] buffer;
        private final String contentType;

        ByteArrayRequestBody(byte[] buffer, String contentType) {
            this.buffer = buffer;
            this.contentType = contentType;
        }

        @Override
        public String contentType() {
            return contentType;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            output.write(buffer);
        }

        @Override
        public boolean repeatable() {
            return true;
        }

        @Override
        public OptionalLong contentLength() {
            return OptionalLong.of(buffer.length);
        }

        @Override
        public void close() {}
    }
}
