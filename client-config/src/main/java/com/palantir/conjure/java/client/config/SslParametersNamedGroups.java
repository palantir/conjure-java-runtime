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

package com.palantir.conjure.java.client.config;

import com.google.common.annotations.VisibleForTesting;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import javax.annotation.Nullable;
import javax.net.ssl.SSLParameters;

/**
 * Reflective shim for {@code SSLParameters#getNamedGroups} and {@code SSLParameters#setNamedGroups}, which were
 * added in JDK 20 while this library compiles against release 17.
 */
final class SslParametersNamedGroups {

    private static final SafeLogger log = SafeLoggerFactory.get(SslParametersNamedGroups.class);

    @Nullable
    private static final MethodHandle GET_NAMED_GROUPS =
            findSslParametersMethod("getNamedGroups", MethodType.methodType(String[].class));

    @Nullable
    private static final MethodHandle SET_NAMED_GROUPS =
            findSslParametersMethod("setNamedGroups", MethodType.methodType(void.class, String[].class));

    private SslParametersNamedGroups() {}

    static boolean canSetNamedGroups() {
        return SET_NAMED_GROUPS != null;
    }

    /** Invokes {@code SSLParameters#getNamedGroups}, returning null if the runtime does not support it. */
    @Nullable
    @VisibleForTesting
    static String[] getNamedGroups(SSLParameters sslParameters) {
        if (GET_NAMED_GROUPS == null) {
            return null;
        }
        try {
            return (String[]) GET_NAMED_GROUPS.invokeExact(sslParameters);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            // getNamedGroups does not declare checked exceptions.
            throw new SafeIllegalStateException("Failed to read TLS named groups", t);
        }
    }

    /** Invokes {@code SSLParameters#setNamedGroups}. Only call when {@link #canSetNamedGroups()} returns true. */
    static void setNamedGroups(SSLParameters sslParameters, String[] namedGroups) {
        Preconditions.checkState(SET_NAMED_GROUPS != null, "SSLParameters#setNamedGroups is unavailable");
        try {
            SET_NAMED_GROUPS.invokeExact(sslParameters, namedGroups);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            // setNamedGroups does not declare checked exceptions.
            throw new SafeIllegalStateException("Failed to configure TLS named groups", t);
        }
    }

    @Nullable
    private static MethodHandle findSslParametersMethod(String name, MethodType type) {
        try {
            return MethodHandles.publicLookup().findVirtual(SSLParameters.class, name, type);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            log.debug(
                    "SSLParameters method is unavailable, TLS named groups will not be modified",
                    SafeArg.of("method", name),
                    e);
            return null;
        }
    }
}
