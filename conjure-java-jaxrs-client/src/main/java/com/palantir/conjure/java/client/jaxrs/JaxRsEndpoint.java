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
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.base.Splitter;
import com.google.common.collect.Iterables;
import com.google.common.collect.ListMultimap;
import com.google.common.net.HttpHeaders;
import com.palantir.conjure.java.client.jaxrs.JaxRsJakartaCompatibility.Annotations;
import com.palantir.conjure.java.client.jaxrs.internal.BinaryBodyBuffer;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.UrlBuilder;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import feign.codec.EncodeException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/** Compile the JAX-RS contract once. Dialogue receives unescaped values and encodes them exactly once. */
final class JaxRsEndpoint implements Endpoint {
    private static final Pattern VARIABLE = Pattern.compile("\\{([^}]+)\\}");
    private static final Splitter PATH_SEGMENTS = Splitter.on('/');
    private static final Splitter QUERY_PAIRS = Splitter.on('&').omitEmptyStrings();
    private static final Pattern UNESCAPED_PERCENT = Pattern.compile("%(?![0-9a-fA-F]{2})");
    private final String serviceName;
    private final String version;
    private final String endpointName;
    private final HttpMethod httpMethod;
    private final ParameterWriter[] writers;
    private final UrlWriter[] urlWriters;

    JaxRsEndpoint(
            JaxRsContract contract,
            Method method,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper,
            BinaryBodyBuffer requestBuffering) {
        Class<?> service = contract.service();
        serviceName = service.getSimpleName();
        version = Optional.ofNullable(service.getPackage().getImplementationVersion())
                .orElse("0.0.0");
        endpointName = method.getName();
        httpMethod = contract.httpMethod(method);

        List<ParameterWriter> params = new ArrayList<>();
        Set<String> unbound = new HashSet<>();
        List<UrlWriter> url = pathWriters(contract.path(method), method, unbound);

        String accept = contract.produces(method);
        if (!accept.isEmpty()) {
            params.add((_args, builder) -> builder.putHeaderParams(HttpHeaders.ACCEPT, accept));
        }

        BodyParameters body = addParameters(contract, method, params, url, unbound);
        Preconditions.checkState(unbound.isEmpty(), "Missing path parameter binding", SafeArg.of("method", method));
        if (body.index() >= 0 || !body.form().isEmpty()) {
            Preconditions.checkState(
                    body.index() == -1 || body.form().isEmpty(),
                    "Cannot mix form parameters and a request body",
                    SafeArg.of("method", method));
            String contentType = contract.consumes(method);
            Type type =
                    body.index() == -1 ? Map.class : contract.resolve(method.getGenericParameterTypes()[body.index()]);
            BodyEncoder encoder =
                    encoder(type, contentType, body.headerIndex() >= 0, jsonMapper, cborMapper, requestBuffering);
            params.add(bodyWriter(body, contentType, encoder));
        }
        writers = params.toArray(ParameterWriter[]::new);
        urlWriters = url.toArray(UrlWriter[]::new);
    }

    private static List<UrlWriter> pathWriters(JaxRsContract.Path path, Method method, Set<String> unbound) {
        List<UrlWriter> url = new ArrayList<>();
        if (path.template().length() > 1) {
            String template = path.template().substring(1);
            for (String segment : PATH_SEGMENTS.split(template)) {
                url.add(segmentWriter(segment, segment.length() == template.length(), unbound));
            }
        }
        if (!path.query().isEmpty()) {
            forEachQuery(path.query(), (name, value) -> {
                Matcher variable = VARIABLE.matcher(value);
                if (variable.matches()) {
                    String key = queryVariable(method, variable.group(1), unbound);
                    url.add(queryWriter(name, key));
                } else {
                    Preconditions.checkState(
                            !value.contains("{"), "Unsupported query template", SafeArg.of("method", method));
                    String decoded = decodeLiteral(value);
                    url.add((_params, builder) -> builder.queryParam(name, decoded));
                }
            });
        }
        return url;
    }

    private static String queryVariable(Method method, String name, Set<String> unbound) {
        Parameter[] parameters = method.getParameters();
        for (int i = 0; i < parameters.length; i++) {
            Annotation query = Annotations.QUERY_PARAM.getAnnotation(parameters[i]);
            if (query != null && JaxRsContract.name(query).equals(name)) {
                return "?" + i;
            }
        }
        unbound.add(name);
        return name;
    }

    private static void forEachQuery(String query, BiConsumer<String, String> consumer) {
        for (String pair : QUERY_PAIRS.split(query)) {
            int split = pair.indexOf('=');
            Preconditions.checkState(split >= 0, "Expected a name and value in query parameter");
            consumer.accept(decodeLiteral(pair.substring(0, split)), pair.substring(split + 1));
        }
    }

    private static UrlWriter queryWriter(String name, String key) {
        return (values, builder) -> {
            for (String value : values.get(key)) {
                builder.queryParam(name, value);
            }
        };
    }

    private record BodyParameters(int index, int headerIndex, List<FormField> form) {}

    private record FormField(String name, int index) {}

    private static BodyParameters addParameters(
            JaxRsContract contract,
            Method method,
            List<ParameterWriter> params,
            List<UrlWriter> url,
            Set<String> unbound) {
        Parameter[] parameters = method.getParameters();
        boolean hasUri = false;
        int bodyIndex = -1;
        int contentTypeIndex = -1;
        List<FormField> form = new ArrayList<>();
        for (int i = 0; i < parameters.length; i++) {
            int index = i;
            Parameter parameter = parameters[index];
            Annotation annotation = binding(parameter);
            if (annotation == null) {
                if (parameter.getType() == URI.class) {
                    Preconditions.checkState(!hasUri, "Multiple URI parameters", SafeArg.of("method", method));
                    hasUri = true;
                    params.add((args, builder) -> writeUri(builder, (URI) args[index]));
                    url.add(0, (values, builder) -> values.get("/").forEach(builder::pathSegment));
                    continue;
                }
                Preconditions.checkState(bodyIndex == -1, "Multiple request bodies", SafeArg.of("method", method));
                bodyIndex = index;
                continue;
            }

            String name = JaxRsContract.name(annotation);
            if (Annotations.PATH_PARAM.matches(annotation.annotationType())) {
                validatePathType(contract.service(), method, index, parameter.getType());
                Preconditions.checkState(
                        unbound.remove(name), "Duplicate or unused path parameter", SafeArg.of("method", method));
                params.add((args, builder) -> builder.putPathParams(
                        name,
                        Preconditions.checkNotNull(args[index], "Missing path parameter")
                                .toString()));
            } else if (Annotations.QUERY_PARAM.matches(annotation.annotationType())) {
                // Custom channels render query parameters through renderPath. Keep them separate from path values.
                String key = "?" + index;
                params.add((args, builder) -> writeQuery(builder, key, args[index]));
                url.add(queryWriter(name, key));
            } else if (Annotations.HEADER_PARAM.matches(annotation.annotationType())) {
                if (HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                    contentTypeIndex = index;
                } else {
                    addHeader(params, name, index);
                }
            } else {
                form.add(new FormField(name, index));
            }
        }
        return new BodyParameters(bodyIndex, contentTypeIndex, form);
    }

    private static void writeUri(Request.Builder builder, @Nullable URI uri) {
        // Only the configured Dialogue channel can select a destination.
        Preconditions.checkArgument(
                uri != null && !uri.isAbsolute() && uri.getRawAuthority() == null && uri.getRawFragment() == null,
                "Expected a relative URI without an authority or fragment");
        String path = uri.getRawPath();
        if (!path.isEmpty()) {
            for (String segment : PATH_SEGMENTS.split(path.startsWith("/") ? path.substring(1) : path)) {
                builder.putPathParams("/", decodeLiteral(segment));
            }
        }
        if (uri.getRawQuery() != null) {
            forEachQuery(uri.getRawQuery(), (name, value) -> builder.putQueryParams(name, decodeLiteral(value)));
        }
    }

    private static void addHeader(List<ParameterWriter> params, String name, int index) {
        if (includeHeader(name)) {
            params.add((args, builder) -> {
                if (args[index] != null) {
                    builder.putHeaderParams(name, Objects.requireNonNullElse(expand(args[index]), ""));
                }
            });
        }
    }

    @Nullable
    private static Annotation binding(Parameter parameter) {
        Annotation result = null;
        for (Annotation annotation : parameter.getAnnotations()) {
            Class<? extends Annotation> type = annotation.annotationType();
            if (Annotations.PATH_PARAM.matches(type)
                    || Annotations.QUERY_PARAM.matches(type)
                    || Annotations.HEADER_PARAM.matches(type)
                    || Annotations.FORM_PARAM.matches(type)) {
                Preconditions.checkState(
                        result == null, "Multiple JAX-RS bindings on a parameter", SafeArg.of("parameter", parameter));
                result = annotation;
            }
        }
        return result;
    }

    private static void validatePathType(Class<?> service, Method method, int index, Class<?> type) {
        boolean guava = type == com.google.common.base.Optional.class;
        if (guava
                || type == Optional.class
                || type == OptionalInt.class
                || type == OptionalLong.class
                || type == OptionalDouble.class) {
            throw new RuntimeException(String.format(
                    "Cannot use %s Optionals with PathParams. (Class: %s, Method: %s, Param: arg%d)",
                    guava ? "Guava" : "Java8", service.getName(), method.getName(), index));
        }
    }

    private static BodyEncoder encoder(
            Type type,
            @Nullable String contentType,
            boolean hasContentTypeParameter,
            ObjectMapper jsonMapper,
            ObjectMapper cborMapper,
            BinaryBodyBuffer requestBuffering) {
        if (type == InputStream.class) {
            // The bytes must remain repeatable across attempts made by Dialogue.
            return value -> requestBuffering.readAndClose((InputStream) value);
        }
        // The legacy text encoder required exactly one Content-Type. The CBOR encoder only required a declaration.
        if (!hasContentTypeParameter && "text/plain".equals(contentType)) {
            if (type == byte[].class) {
                return value -> (byte[]) value;
            }
            return value -> {
                Preconditions.checkArgument(type == String.class, "Expected a String or byte[] body for text/plain");
                return ((String) value).getBytes(StandardCharsets.UTF_8);
            };
        }
        ObjectMapper mapper = "application/cbor".equals(contentType) ? cborMapper : jsonMapper;
        ObjectWriter writer = mapper.writerFor(mapper.constructType(type));
        return writer::writeValueAsBytes;
    }

    private static ParameterWriter bodyWriter(
            BodyParameters parameters, @Nullable String declaredContentType, BodyEncoder encoder) {
        return (args, builder) -> {
            int headerIndex = parameters.headerIndex();
            String contentType = declaredContentType;
            if (contentType == null && headerIndex >= 0 && args[headerIndex] != null) {
                contentType = expand(args[headerIndex]);
            }
            Object body = parameters.index() == -1 ? formValues(parameters.form(), args) : args[parameters.index()];
            Preconditions.checkArgument(body != null, "Body parameter must not be null");
            byte[] bytes;
            try {
                bytes = encoder.encode(body);
            } catch (EncodeException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new EncodeException(e.getMessage(), e);
            }
            if (contentType == null || contentType.isEmpty()) {
                if (bytes.length == 0) {
                    return;
                }
                contentType = "application/json";
            }
            builder.body(new ByteArrayRequestBody(bytes, contentType));
        };
    }

    private static Map<String, Object> formValues(List<FormField> form, Object[] args) {
        Map<String, Object> values = new LinkedHashMap<>();
        // Visit fields in declaration order so the last non-null argument for each name wins.
        for (FormField field : form) {
            Object value = args[field.index()];
            if (value != null) {
                values.put(field.name(), value);
            }
        }
        return values;
    }

    private interface BodyEncoder {
        byte[] encode(Object value) throws IOException;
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

    private static UrlWriter segmentWriter(String segment, boolean onlySegment, Set<String> unbound) {
        Matcher variable = VARIABLE.matcher(segment);
        if (variable.matches()) {
            String name = variable.group(1);
            unbound.add(name);
            return (params, url) -> {
                String value = Iterables.getOnlyElement(params.get(name));
                if (!onlySegment || !value.isEmpty()) {
                    url.pathSegment(value);
                }
            };
        }
        if (!segment.contains("{")) {
            String decoded = decodeLiteral(segment);
            return (_params, url) -> url.pathSegment(decoded);
        }
        List<SegmentPart> parts = new ArrayList<>();
        int offset = 0;
        while (variable.find()) {
            String prefix = decodeLiteral(segment.substring(offset, variable.start()));
            String name = variable.group(1);
            unbound.add(name);
            parts.add((params, builder) -> builder.append(prefix).append(Iterables.getOnlyElement(params.get(name))));
            offset = variable.end();
        }
        String suffix = decodeLiteral(segment.substring(offset));
        return (params, url) -> {
            StringBuilder builder = new StringBuilder();
            for (SegmentPart part : parts) {
                part.append(params, builder);
            }
            url.pathSegment(builder.append(suffix).toString());
        };
    }

    private static String decodeLiteral(String value) {
        // Percent escapes in the annotation are already encoded. Parameter values are always literal.
        String encoded = value.indexOf('%') < 0
                ? value
                : UNESCAPED_PERCENT.matcher(value).replaceAll("%25");
        return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    }

    private static boolean includeHeader(String name) {
        return !HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)
                && !"dialogue-method".equalsIgnoreCase(name)
                && !"dialogue-endpoint-name".equalsIgnoreCase(name);
    }

    private static void writeQuery(Request.Builder builder, String key, @Nullable Object value) {
        if (value instanceof Iterable<?> values) {
            for (Object element : values) {
                builder.putPathParams(key, String.valueOf(element));
            }
        } else if (value != null) {
            String expanded = expand(value);
            if (expanded != null) {
                builder.putPathParams(key, expanded);
            }
        }
    }

    @Nullable
    private static String expand(Object value) {
        if (value instanceof Optional<?> optional) {
            return Objects.toString(optional.orElse(null), null);
        }
        if (value instanceof com.google.common.base.Optional<?> optional) {
            return Objects.toString(optional.orNull(), null);
        }
        if (value instanceof OptionalInt optional) {
            return optional.isPresent() ? Integer.toString(optional.getAsInt()) : null;
        }
        if (value instanceof OptionalLong optional) {
            return optional.isPresent() ? Long.toString(optional.getAsLong()) : null;
        }
        if (value instanceof OptionalDouble optional) {
            return optional.isPresent() ? Double.toString(optional.getAsDouble()) : null;
        }
        return value.toString();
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
