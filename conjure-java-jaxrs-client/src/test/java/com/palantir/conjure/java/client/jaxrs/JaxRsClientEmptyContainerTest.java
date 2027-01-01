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

import static org.assertj.core.api.Assertions.assertThat;

import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.client.jaxrs.feignimpl.EmptyContainerDecoderTest.Alias1;
import com.palantir.conjure.java.client.jaxrs.feignimpl.EmptyContainerDecoderTest.Alias2;
import com.palantir.conjure.java.client.jaxrs.feignimpl.EmptyContainerDecoderTest.Alias3;
import com.palantir.conjure.java.client.jaxrs.feignimpl.EmptyContainerDecoderTest.AliasAlias1;
import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import jakarta.ws.rs.GET;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public final class JaxRsClientEmptyContainerTest extends TestBase {

    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> server = ExtensionsWrapper.toExtension(new MockWebServer());

    private Service client;

    @BeforeEach
    public void before() {
        client = JaxRsClient.create(
                Service.class,
                AGENT,
                NoOpHostEventsSink.INSTANCE,
                createTestConfig("http://localhost:" + server.getResource().getPort()));
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
    }

    private interface Service {
        @GET
        Alias1 optional();

        @GET
        Alias2 optionalInt();

        @GET
        Alias3 optionalDouble();

        @GET
        AliasAlias1 nested();
    }

    @Test
    public void http_204_turns_empty_body_into_alias_of_OptionalEmpty() {
        assertThat(client.optional()).isEqualTo(Alias1.of(Optional.empty()));
    }

    @Test
    public void http_204_turns_empty_body_into_alias_of_OptionalInt() {
        assertThat(client.optionalInt()).isEqualTo(Alias2.of(OptionalInt.empty()));
    }

    @Test
    public void http_204_turns_empty_body_into_alias_of_OptionalDouble() {
        assertThat(client.optionalDouble()).isEqualTo(Alias3.of(OptionalDouble.empty()));
    }

    @Test
    public void http_204_can_handle_alias_of_alias_of_optional_string() {
        assertThat(client.nested()).isEqualTo(AliasAlias1.of(Alias1.of(Optional.empty())));
    }

    @Test
    public void http_204_reuses_the_same_instance_each_time() {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        Object first = client.optional();
        Object second = client.optional();
        assertThat(first).isSameAs(second);
    }
}
