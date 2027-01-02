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

package com.palantir.conjure.java.client.jaxrs.internal;

import com.codahale.metrics.Meter;
import com.palantir.conjure.java.client.jaxrs.internal.FeignClientMetrics.DangerousBuffering_Direction;
import com.palantir.logsafe.Safe;
import com.palantir.tritium.metrics.registry.SharedTaggedMetricRegistries;
import java.io.IOException;
import java.io.InputStream;

/** Shared by the direct client and legacy binary adapters to retain the existing buffering meters. */
public final class BinaryBodyBuffer {
    private final Meter meter;

    public static BinaryBodyBuffer request(@Safe String client) {
        return new BinaryBodyBuffer(client, DangerousBuffering_Direction.REQUEST);
    }

    public static BinaryBodyBuffer response(@Safe String client) {
        return new BinaryBodyBuffer(client, DangerousBuffering_Direction.RESPONSE);
    }

    @SuppressWarnings("deprecation") // The legacy API has no TaggedMetricRegistry.
    private BinaryBodyBuffer(@Safe String client, DangerousBuffering_Direction direction) {
        meter = FeignClientMetrics.of(SharedTaggedMetricRegistries.getSingleton())
                .dangerousBuffering()
                .client(client)
                .direction(direction)
                .build();
    }

    public byte[] read(InputStream input) throws IOException {
        byte[] bytes = input.readAllBytes();
        meter.mark(Math.max(1, bytes.length));
        return bytes;
    }

    public byte[] readAndClose(InputStream input) throws IOException {
        try {
            return read(input);
        } finally {
            try {
                input.close();
            } catch (IOException ignored) {
                // Preserve the buffered bytes or the original read failure, as in Feign 8.
            }
        }
    }
}
