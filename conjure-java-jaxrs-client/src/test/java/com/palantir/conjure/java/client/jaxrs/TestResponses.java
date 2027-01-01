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

import feign.Request;
import feign.Response;
import java.util.Map;

public final class TestResponses {
    private TestResponses() {}

    public static Response.Builder response(int status) {
        return Response.builder()
                .request(Request.create(
                        Request.HttpMethod.GET, "https://example.com", Map.of(), Request.Body.empty(), null))
                .status(status);
    }
}
