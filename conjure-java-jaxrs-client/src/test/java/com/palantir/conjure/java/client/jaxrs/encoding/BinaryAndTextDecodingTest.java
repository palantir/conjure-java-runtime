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

package com.palantir.conjure.java.client.jaxrs.encoding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonParseException;
import com.palantir.conjure.java.client.jaxrs.JaxRsClient;
import com.palantir.conjure.java.client.jaxrs.TestBase;
import com.palantir.conjure.java.okhttp.HostMetricsRegistry;
import com.palantir.logsafe.exceptions.SafeUncheckedIoException;
import com.palantir.undertest.UndertowServerExtension;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public final class BinaryAndTextDecodingTest extends TestBase {

    @RegisterExtension
    public static final UndertowServerExtension undertow = GuavaTestServer.createUndertow();

    private GuavaTestServer.TestService service;

    @BeforeEach
    public void before() {
        String endpointUri = "http://localhost:" + undertow.getLocalPort();
        service = JaxRsClient.create(
                GuavaTestServer.TestService.class, AGENT, new HostMetricsRegistry(), createTestConfig(endpointUri));
    }

    @ParameterizedTest
    @ValueSource(strings = {"bytes", "", "雪"})
    public void decodesInputStreamEvenWhenContentTypeIsText(String value) throws IOException {
        try (InputStream decoded = service.writeInputStream(value)) {
            assertThat(decoded.readAllBytes()).isEqualTo(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void encodesInputStreamWithoutJsonEscaping() {
        String value = "bytes";
        assertThat(service.readInputStream(new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8))))
                .isEqualTo(value);
    }

    @Test
    public void decodesTextAndRejectsMissingRequiredValues() {
        assertThat(service.getString("string")).isEqualTo("string");
        assertThatThrownBy(() -> service.getString(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    public void rejectsPlainTextWhenTheServerDeclaresJson() {
        assertThatThrownBy(() -> service.getJsonString("foo"))
                .isInstanceOf(SafeUncheckedIoException.class)
                .hasCauseInstanceOf(JsonParseException.class);
    }
}
