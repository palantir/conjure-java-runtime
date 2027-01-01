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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import com.palantir.conjure.java.serialization.ObjectMappers;
import jakarta.ws.rs.GET;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import javax.annotation.processing.Generated;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class EmptyContainerDecoderTest extends TestBase {

    private static final JsonMapper mapper = ObjectMappers.newClientJsonMapper();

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
    public void prove_jackson_doesnt_work_out_of_the_box() throws IOException {
        assertThat(mapper.readValue("null", Alias1.class)).isNull(); // we want `Alias1.of(Optional.empty())`
        assertThat(mapper.readValue("null", Alias3.class)).isNull();
    }

    @Test
    public void capture_jackson_optional_handling_behaviour() throws IOException {
        assertThat(mapper.readValue("null", com.google.common.base.Optional.class))
                .isEqualTo(com.google.common.base.Optional.absent());
        assertThat(mapper.readValue("null", OptionalInt.class)).isEqualTo(OptionalInt.empty());
        assertThat(mapper.readValue("null", OptionalDouble.class)).isEqualTo(OptionalDouble.empty());
        assertThat(mapper.readValue("null", OptionalLong.class)).isEqualTo(OptionalLong.empty());
    }

    @Test
    public void capture_jackson_collection_behavior() throws IOException {
        assertThat(mapper.readValue("null", List.class)).isNull();
        assertThat(mapper.readValue("null", Map.class)).isNull();
        assertThat(mapper.readValue("null", Set.class)).isNull();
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

    @Generated("com.palantir.conjure.java.types.AliasGenerator")
    private static final class Alias1 {
        private final Optional<String> value;

        private Alias1(Optional<String> value) {
            Objects.requireNonNull(value, "value cannot be null");
            this.value = value;
        }

        @JsonValue
        public Optional<String> get() {
            return value;
        }

        @Override
        public String toString() {
            return value.toString();
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof Alias1 && this.value.equals(((Alias1) other).value));
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @JsonCreator
        public static Alias1 of(Optional<String> value) {
            return new Alias1(value);
        }
    }

    @Generated("com.palantir.conjure.java.types.AliasGenerator")
    private static final class Alias2 {
        private final OptionalInt value;

        private Alias2(OptionalInt value) {
            Objects.requireNonNull(value, "value cannot be null");
            this.value = value;
        }

        @JsonValue
        public OptionalInt get() {
            return value;
        }

        @Override
        public String toString() {
            return value.toString();
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof Alias2 && this.value.equals(((Alias2) other).value));
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @JsonCreator
        public static Alias2 of(OptionalInt value) {
            return new Alias2(value);
        }
    }

    @Generated("com.palantir.conjure.java.types.AliasGenerator")
    private static final class Alias3 {
        private final OptionalDouble value;

        private Alias3(OptionalDouble value) {
            Objects.requireNonNull(value, "value cannot be null");
            this.value = value;
        }

        @JsonValue
        public OptionalDouble get() {
            return value;
        }

        @Override
        public String toString() {
            return value.toString();
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof Alias3 && this.value.equals(((Alias3) other).value));
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @JsonCreator
        public static Alias3 of(OptionalDouble value) {
            return new Alias3(value);
        }
    }

    @Generated("com.palantir.conjure.java.types.AliasGenerator")
    private static final class AliasAlias1 {
        private final Alias1 value;

        private AliasAlias1(Alias1 value) {
            Objects.requireNonNull(value, "value cannot be null");
            this.value = value;
        }

        @JsonValue
        public Alias1 get() {
            return value;
        }

        @Override
        public String toString() {
            return value.toString();
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof AliasAlias1 && this.value.equals(((AliasAlias1) other).value));
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @JsonCreator
        public static AliasAlias1 of(Alias1 value) {
            return new AliasAlias1(value);
        }
    }
}
