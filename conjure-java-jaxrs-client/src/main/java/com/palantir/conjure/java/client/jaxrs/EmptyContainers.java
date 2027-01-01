/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/** Constructs the empty value of a collection, optional or generated alias of a container. */
final class EmptyContainers {
    private EmptyContainers() {}

    static Object create(Class<?> type, ObjectMapper mapper) {
        return Preconditions.checkNotNull(
                create(type, mapper, 10),
                "Unable to construct an empty instance for return type",
                SafeArg.of("type", type));
    }

    @Nullable
    private static Object create(Class<?> type, ObjectMapper mapper, int remainingDepth) {
        if (List.class.isAssignableFrom(type)) {
            return Collections.emptyList();
        }
        if (Set.class.isAssignableFrom(type)) {
            return Collections.emptySet();
        }
        if (Map.class.isAssignableFrom(type)) {
            return Collections.emptyMap();
        }

        try {
            Object value = mapper.readValue("null", type);
            if (value != null) {
                return value;
            }
        } catch (IOException ignored) {
            // Some generated aliases require an actual empty optional instead of JSON null.
        }
        for (Method method : type.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())
                    && method.getParameterCount() == 1
                    && method.isAnnotationPresent(JsonCreator.class)) {
                return invokeFactory(method, mapper, remainingDepth);
            }
        }
        return null;
    }

    @Nullable
    private static Object invokeFactory(Method method, ObjectMapper mapper, int remainingDepth) {
        Preconditions.checkState(remainingDepth > 0, "Exceeded maximum recursion depth for @JsonCreator");
        Object argument = create(method.getParameterTypes()[0], mapper, remainingDepth - 1);
        if (argument == null) {
            return null;
        }
        try {
            return method.invoke(null, argument);
        } catch (ReflectiveOperationException e) {
            throw new SafeIllegalStateException("Could not create empty alias", e);
        }
    }
}
