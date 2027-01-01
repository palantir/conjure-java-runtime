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

import com.google.common.reflect.TypeToken;
import com.palantir.conjure.java.client.jaxrs.JaxRsJakartaCompatibility.Annotations;
import com.palantir.dialogue.HttpMethod;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import javax.annotation.Nullable;

/** Bind both supported JAX-RS namespaces without requiring either API on the runtime classpath. */
final class JaxRsContract {
    private final Class<?> service;

    @Nullable
    private final TypeToken<?> serviceType;

    private final String basePath;
    private final String consumes;
    private final String produces;

    JaxRsContract(Class<?> type) {
        Preconditions.checkArgument(type.isInterface(), "JAX-RS service must be an interface");
        Preconditions.checkState(type.getTypeParameters().length == 0, "JAX-RS service must have concrete types");
        Class<?>[] parents = type.getInterfaces();
        Preconditions.checkState(parents.length <= 1, "JAX-RS service may extend at most one interface");
        service = type;
        serviceType = parents.length == 0 ? null : TypeToken.of(type);
        // A child path prefixes the inherited path. Its media types override the parent's defaults.
        Class<?> parent = parents.length == 0 ? Object.class : parents[0];
        basePath = basePath(type) + basePath(parent);
        consumes = mediaType(type, Annotations.CONSUMES, mediaType(parent, Annotations.CONSUMES, "application/json"));
        produces = mediaType(type, Annotations.PRODUCES, mediaType(parent, Annotations.PRODUCES, ""));
    }

    Class<?> service() {
        return service;
    }

    Type resolve(Type type) {
        return serviceType == null || type instanceof Class<?>
                ? type
                : serviceType.resolveType(type).getType();
    }

    HttpMethod httpMethod(Method method) {
        HttpMethod result = null;
        for (Annotation annotation : method.getAnnotations()) {
            Annotation http = Annotations.HTTP_METHOD.getAnnotation(annotation.annotationType());
            if (http != null) {
                Preconditions.checkState(
                        result == null, "Method contains multiple HTTP methods", SafeArg.of("method", method));
                String verb = name(http);
                try {
                    result = HttpMethod.valueOf(verb);
                } catch (IllegalArgumentException e) {
                    throw new SafeIllegalArgumentException(
                            "Unsupported HTTP method", e, SafeArg.of("method", method), SafeArg.of("httpMethod", verb));
                }
            }
        }
        if (result == null) {
            throw new SafeIllegalStateException(
                    "Method not annotated with HTTP method type", SafeArg.of("method", method));
        }
        return result;
    }

    String path(Method method) {
        return basePath + pathOf(method);
    }

    String consumes(Method method) {
        return mediaType(method, Annotations.CONSUMES, consumes);
    }

    String produces(Method method) {
        return mediaType(method, Annotations.PRODUCES, produces);
    }

    private static String basePath(Class<?> type) {
        String path = pathOf(type);
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String pathOf(AnnotatedElement element) {
        Annotation annotation = Annotations.PATH.getAnnotation(element);
        if (annotation == null) {
            return "";
        }
        String path = name(annotation);
        return path.startsWith("/") ? path : "/" + path;
    }

    private static String mediaType(AnnotatedElement element, Annotations kind, String fallback) {
        Annotation annotation = kind.getAnnotation(element);
        if (annotation == null) {
            return fallback;
        }
        String[] types = (String[]) value(annotation);
        Preconditions.checkState(
                types.length > 0 && !types[0].isEmpty(), "Expected a media type", SafeArg.of("annotation", kind));
        return types[0];
    }

    static String name(Annotation annotation) {
        String name = (String) value(annotation);
        Preconditions.checkState(
                !name.isEmpty(),
                "Empty JAX-RS annotation value",
                SafeArg.of("annotation", annotation.annotationType()));
        return name;
    }

    private static Object value(Annotation annotation) {
        try {
            return annotation.annotationType().getMethod("value").invoke(annotation);
        } catch (ReflectiveOperationException e) {
            throw new SafeIllegalStateException(
                    "Failed to read annotation value", e, SafeArg.of("annotation", annotation.annotationType()));
        }
    }
}
