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

package com.palantir.conjure.java.client.jaxrs.feignimpl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Provides case-insensitive lookups for header maps that may use different capitalization. */
public final class HeaderAccessUtils {
    private HeaderAccessUtils() {}

    public static boolean caseInsensitiveContains(Map<String, Collection<String>> headers, String headerName) {
        for (String key : headers.keySet()) {
            if (headerName.equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Compares the keys of the map to the headerName in a case-insensitive manner and returns null if it was never
     * found.
     */
    public static Collection<String> caseInsensitiveGet(Map<String, Collection<String>> headers, String headerName) {
        List<String> result = new ArrayList<>();
        boolean neverFound = true;
        for (Map.Entry<String, Collection<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (headerName.equalsIgnoreCase(key)) {
                neverFound = false;
                result.addAll(entry.getValue());
            }
        }
        return neverFound ? null : result;
    }
}
