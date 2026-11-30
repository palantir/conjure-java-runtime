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

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

/** Binds invocation arguments to a fresh request using metadata compiled from a JAX-RS method. */
final class RequestBinder {
    private final MethodMetadata metadata;
    private final Encoder encoder;
    private final Map<Integer, Expander> expanders = new LinkedHashMap<>();

    RequestBinder(MethodMetadata metadata, Encoder encoder) {
        this.metadata = metadata;
        this.encoder = encoder;
        if (metadata.indexToExpander() != null) {
            expanders.putAll(metadata.indexToExpander());
        } else {
            metadata.indexToExpanderClass().forEach((index, type) -> {
                try {
                    expanders.put(index, type.getDeclaredConstructor().newInstance());
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    Request bind(Object[] args) {
        RequestTemplate request = new RequestTemplate(metadata.template());
        if (metadata.urlIndex() != null) {
            int index = metadata.urlIndex();
            Util.checkArgument(args[index] != null, "URI parameter %s was null", index);
            request.insert(0, String.valueOf(args[index]));
        }

        Map<String, Object> variables = bindNamedVariables(args);
        encodePayload(args, variables, request);
        request.resolve(variables);

        if (metadata.queryMapIndex() != null) {
            addMap(args[metadata.queryMapIndex()], request, false, metadata.queryMapEncoded());
        }
        if (metadata.headerMapIndex() != null) {
            addMap(args[metadata.headerMapIndex()], request, true, false);
        }
        return request.request();
    }

    private Map<String, Object> bindNamedVariables(Object[] args) {
        Map<String, Object> variables = new LinkedHashMap<>();
        for (Entry<Integer, Collection<String>> entry : metadata.indexToName().entrySet()) {
            int index = entry.getKey();
            Object value = args[index];
            if (value == null) {
                continue;
            }
            Expander expander = expanders.get(index);
            if (expander != null) {
                value = expand(expander, value);
            }
            for (String name : entry.getValue()) {
                variables.put(name, value);
            }
        }

        return variables;
    }

    private void encodePayload(Object[] args, Map<String, Object> variables, RequestTemplate request) {
        if (!metadata.formParams().isEmpty()) {
            Map<String, Object> form = new LinkedHashMap<>();
            for (String name : metadata.formParams()) {
                if (variables.containsKey(name)) {
                    form.put(name, variables.get(name));
                }
            }
            encoder.encode(form, Encoder.MAP_STRING_WILDCARD, request);
        } else if (metadata.bodyIndex() != null) {
            int index = metadata.bodyIndex();
            Object body = args[index];
            Util.checkArgument(body != null, "Body parameter %s was null", index);
            encoder.encode(body, metadata.bodyType(), request);
        }
    }

    private static Object expand(Expander expander, Object value) {
        if (value instanceof Iterable<?> iterable) {
            List<String> expanded = new ArrayList<>();
            for (Object item : iterable) {
                if (item != null) {
                    expanded.add(expander.expand(item));
                }
            }
            return expanded;
        }
        return expander.expand(value);
    }

    private static void addMap(Object argument, RequestTemplate request, boolean header, boolean encoded) {
        Map<?, ?> map = (Map<?, ?>) argument;
        for (Entry<?, ?> entry : map.entrySet()) {
            Object key = entry.getKey();
            Util.checkState(
                    key.getClass() == String.class,
                    "%s key must be a String: %s",
                    header ? "HeaderMap" : "QueryMap",
                    key);
            List<String> values = new ArrayList<>();
            Object value = entry.getValue();
            if (value instanceof Iterable<?> iterable) {
                for (Object item : iterable) {
                    values.add(item == null ? null : item.toString());
                }
            } else {
                values.add(value == null ? null : value.toString());
            }
            if (header) {
                request.header((String) key, values);
            } else {
                request.query(encoded, (String) key, values);
            }
        }
    }
}
