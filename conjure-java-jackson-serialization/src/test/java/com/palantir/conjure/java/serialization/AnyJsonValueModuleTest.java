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

package com.palantir.conjure.java.serialization;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.JsonView;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.util.StdConverter;
import com.palantir.conjure.java.lib.Bytes;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class AnyJsonValueModuleTest {

    private static final UUID ID = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
    private static final ObjectMapper JSON = ObjectMappers.newServerJsonMapper();

    /** Each binary format with and without the module. The module only changes writing, so either reads. */
    static Stream<Arguments> formats() {
        return Stream.of(
                Arguments.of(
                        ObjectMappers.newServerSmileMapper().registerModule(new AnyJsonValueModule()),
                        ObjectMappers.newServerSmileMapper()),
                Arguments.of(
                        ObjectMappers.newServerCborMapper().registerModule(new AnyJsonValueModule()),
                        ObjectMappers.newServerCborMapper()));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void typedUuidsStayBinaryNextToAnyUuids(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Mixed value = new Mixed(ID, ID);
        byte[] bytes = write(withModule, Mixed.class, value);
        assertMatchesJson(plain, Mixed.class, value, bytes);
        try (JsonParser parser = plain.createParser(bytes)) {
            assertThat(tokenOf(parser, "typed")).isEqualTo(JsonToken.VALUE_EMBEDDED_OBJECT);
            assertThat(tokenOf(parser, "any")).isEqualTo(JsonToken.VALUE_STRING);
        }
    }

    @ParameterizedTest
    @MethodSource("formats")
    void anyPropertiesMatchJson(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Nested value = new Nested(Optional.of(untypedValues()), List.of(untypedValues()), List.of(ID));
        assertMatchesJson(plain, Nested.class, value, write(withModule, Nested.class, value));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void anyAliasesMatchJson(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        assertMatchesJson(plain, Alias.class, new Alias(ID), write(withModule, Alias.class, new Alias(ID)));
        MapAlias mapAlias = new MapAlias(untypedValues());
        assertMatchesJson(plain, MapAlias.class, mapAlias, write(withModule, MapAlias.class, mapAlias));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void anyRootValuesMatchJson(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        assertRootMatchesJson(withModule, plain, new TypeReference<Object>() {}, ID);
        assertRootMatchesJson(withModule, plain, new TypeReference<Object>() {}, untypedValues());
        assertRootMatchesJson(withModule, plain, new TypeReference<Map<String, Object>>() {}, untypedValues());
        assertRootMatchesJson(withModule, plain, new TypeReference<Optional<Object>>() {}, Optional.of(ID));
        assertRootMatchesJson(
                withModule, plain, new TypeReference<List<Map<String, Object>>>() {}, List.of(untypedValues()));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void emptyAnyPropertiesAreLeftOut(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Excluded value = new Excluded(Optional.empty(), Map.of(), null);
        byte[] bytes = write(withModule, Excluded.class, value);
        assertThat(plain.readTree(bytes)).isEqualTo(JSON.readTree(JSON.writeValueAsBytes(value)));
        assertThat(plain.readTree(bytes).isEmpty()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("formats")
    void typedValuesAreUnchanged(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Typed value = new Typed(ID, Bytes.from(new byte[] {1, 2, 3}), Double.NaN, 0.1f, new BigDecimal("1.25"));
        assertThat(write(withModule, Typed.class, value)).isEqualTo(write(plain, Typed.class, value));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void anyGettersAreUnchanged(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Unknown unknown = new Unknown();
        unknown.put("id", ID);
        unknown.put("float", 0.1f);
        assertThat(write(withModule, Unknown.class, unknown)).isEqualTo(write(plain, Unknown.class, unknown));

        ViewedUnknown viewed = new ViewedUnknown();
        viewed.put("id", ID);
        assertThat(withModule.writerWithView(Public.class).writeValueAsBytes(viewed))
                .isEqualTo(plain.writerWithView(Public.class).writeValueAsBytes(viewed));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void propertyAnnotationsStillApply(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("absent", null);
        nullValue.put("id", ID);
        List<Object> values = List.of(
                new Explicit(5),
                new ContentSerializer(Map.of("key", ID)),
                new KeySerializer(Map.of("key", ID)),
                new ContentInclusion(nullValue),
                new StringShape(123),
                new StringShape(null),
                new NullSerializer(null),
                new Converted(ID),
                new Unwrapped(new Mixed(ID, ID)),
                new ArrayShape(1, ID));
        for (Object value : values) {
            assertThat(plain.readTree(write(withModule, value.getClass(), value)))
                    .as("%s", value)
                    .isEqualTo(JSON.readTree(JSON.writeValueAsBytes(value)));
        }
    }

    @ParameterizedTest
    @MethodSource("formats")
    void viewsStillApply(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Viewed value = new Viewed(ID, ID);
        byte[] bytes = withModule.writerWithView(Public.class).writeValueAsBytes(value);
        assertThat(plain.readTree(bytes))
                .isEqualTo(JSON.readTree(JSON.writerWithView(Public.class).writeValueAsBytes(value)));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void unwrappedTypedObjectsKeepTypedUuidsBinary(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        try (JsonParser parser =
                plain.createParser(write(withModule, UnwrappedTyped.class, new UnwrappedTyped(new Mixed(ID, ID))))) {
            assertThat(tokenOf(parser, "inner.typed")).isEqualTo(JsonToken.VALUE_EMBEDDED_OBJECT);
            assertThat(tokenOf(parser, "inner.any")).isEqualTo(JsonToken.VALUE_STRING);
        }
    }

    @ParameterizedTest
    @MethodSource("formats")
    void anyUnionVariantsMatchJson(ObjectMapper withModule, ObjectMapper plain) throws IOException {
        Union value = new Union(new AnyWrapper(untypedValues()));
        assertThat(plain.readTree(write(withModule, Union.class, value)))
                .isEqualTo(JSON.readTree(JSON.writeValueAsBytes(value)));
    }

    private static Map<String, Object> untypedValues() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("uuid", ID);
        value.put("bytes", Bytes.from(new byte[] {1, 2, 3}));
        value.put("byteArray", new byte[] {4, 5});
        value.put("byteBuffer", ByteBuffer.wrap(new byte[] {6}));
        value.put("nan", Double.NaN);
        value.put("infinity", Double.POSITIVE_INFINITY);
        value.put("negativeInfinity", Float.NEGATIVE_INFINITY);
        value.put("float", 1.1f);
        value.put("tenthFloat", 0.1f);
        value.put("double", 1.2345678901234567d);
        value.put("doubles", new double[] {1.0, Double.NaN});
        value.put("decimal", new BigDecimal("1.25"));
        value.put("wholeDecimal", new BigDecimal("100"));
        value.put("exponentDecimal", new BigDecimal("1E+2"));
        value.put("smallBigInteger", BigInteger.valueOf(42));
        value.put("longBigInteger", BigInteger.TWO.pow(40));
        value.put("bigInteger", BigInteger.TWO.pow(70));
        value.put("long", Long.MAX_VALUE);
        value.put("smallLong", 3L);
        value.put("short", (short) 4);
        value.put("int", 5);
        value.put("boolean", true);
        value.put("string", "text");
        value.put("null", null);
        // A typed object inside an any is still an any to its reader, so its UUID is written as a string too.
        value.put("object", new Mixed(ID, Double.NaN));
        List<Object> nested = new ArrayList<>();
        nested.add(ID);
        Map<String, Object> inner = new HashMap<>();
        inner.put("list", List.of(0.1f, new byte[] {7}));
        nested.add(inner);
        value.put("nested", nested);
        return value;
    }

    private static <T> void assertMatchesJson(ObjectMapper reader, Type type, T value, byte[] bytes)
            throws IOException {
        JavaType javaType = JSON.constructType(type);
        Object expected =
                JSON.readerFor(javaType).readValue(JSON.writerFor(javaType).writeValueAsBytes(value));
        assertThat((Object) reader.readerFor(javaType).readValue(bytes)).isEqualTo(expected);
    }

    private static <T> void assertRootMatchesJson(
            ObjectMapper withModule, ObjectMapper plain, TypeReference<T> type, T value) throws IOException {
        assertThat(AnyJsonValueModule.isAny(JSON.constructType(type))).isTrue();
        assertMatchesJson(plain, type.getType(), value, write(withModule, type.getType(), value));
    }

    /** Writes the way a wire encoding using the module does, including for root {@code any} values. */
    private static byte[] write(ObjectMapper mapper, Type type, Object value) throws IOException {
        JavaType javaType = mapper.constructType(type);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (AnyJsonValueModule.isAny(javaType)) {
            try (JsonGenerator generator = AnyJsonValueModule.jsonValueGenerator(mapper.createGenerator(out))) {
                mapper.writerFor(javaType).writeValue(generator, value);
            }
        } else {
            mapper.writerFor(javaType).writeValue(out, value);
        }
        return out.toByteArray();
    }

    private static JsonToken tokenOf(JsonParser parser, String field) throws IOException {
        while (parser.nextToken() != null) {
            if (parser.currentToken() == JsonToken.FIELD_NAME
                    && parser.currentName().equals(field)) {
                return parser.nextToken();
            }
        }
        throw new AssertionError("Missing field " + field);
    }

    record Mixed(
            @JsonProperty("typed") UUID typed,
            @JsonProperty("any") Object any) {}

    record Nested(
            @JsonProperty("optional") Optional<Object> optional,
            @JsonProperty("items") List<Map<String, Object>> items,
            @JsonProperty("typed") List<UUID> typed) {}

    record Alias(@JsonValue Object value) {}

    record MapAlias(@JsonValue Map<String, Object> value) {}

    record Excluded(
            @JsonProperty("optional") @JsonInclude(JsonInclude.Include.NON_ABSENT)
            Optional<Object> optional,

            @JsonProperty("map") @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> map,

            @JsonProperty("any") @JsonInclude(JsonInclude.Include.NON_NULL)
            Object any) {}

    record Typed(
            @JsonProperty("id") UUID id,
            @JsonProperty("bytes") Bytes bytes,
            @JsonProperty("nan") double nan,
            @JsonProperty("float") float flt,
            @JsonProperty("decimal") BigDecimal decimal) {}

    record Explicit(
            @JsonProperty("any") @JsonSerialize(using = ConstantSerializer.class)
            Object any) {}

    record ContentSerializer(
            @JsonProperty("map") @JsonSerialize(contentUsing = ConstantSerializer.class)
            Map<String, Object> map) {}

    record KeySerializer(
            @JsonProperty("map") @JsonSerialize(keyUsing = ConstantKeySerializer.class)
            Map<String, Object> map) {}

    record ContentInclusion(
            @JsonProperty("map") @JsonInclude(content = JsonInclude.Include.NON_NULL)
            Map<String, Object> map) {}

    record StringShape(
            @JsonProperty("any") @JsonFormat(shape = JsonFormat.Shape.STRING)
            Object any) {}

    record Unwrapped(@JsonUnwrapped Object any) {}

    interface Public {}

    interface Internal {}

    record Viewed(
            @JsonProperty("visible") @JsonView(Public.class) Object visible,

            @JsonProperty("hidden") @JsonView(Internal.class)
            Object hidden) {}

    record UnwrappedTyped(@JsonUnwrapped(prefix = "inner.") Mixed inner) {}

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    @JsonPropertyOrder({"number", "any"})
    record ArrayShape(
            @JsonProperty("number") int number,
            @JsonProperty("any") Object any) {}

    record NullSerializer(
            @JsonProperty("any") @JsonSerialize(nullsUsing = ConstantSerializer.class)
            Object any) {}

    record Converted(
            @JsonProperty("any") @JsonSerialize(converter = ConstantConverter.class)
            Object any) {}

    static final class ConstantConverter extends StdConverter<Object, String> {
        @Override
        public String convert(Object _value) {
            return "converted";
        }
    }

    static final class ConstantSerializer extends JsonSerializer<Object> {
        @Override
        public void serialize(Object _value, JsonGenerator generator, SerializerProvider _provider) throws IOException {
            generator.writeString("constant");
        }
    }

    static final class ConstantKeySerializer extends JsonSerializer<Object> {
        @Override
        public void serialize(Object _value, JsonGenerator generator, SerializerProvider _provider) throws IOException {
            generator.writeFieldName("constantKey");
        }
    }

    /** Holds properties the way a generated union holds an unknown variant. */
    static final class Unknown {
        private final Map<String, Object> values = new LinkedHashMap<>();

        @JsonAnyGetter
        Map<String, Object> values() {
            return values;
        }

        @JsonAnySetter
        void put(String key, Object value) {
            values.put(key, value);
        }
    }

    static final class ViewedUnknown {
        private final Map<String, Object> values = new LinkedHashMap<>();

        @JsonView(Public.class)
        @JsonAnyGetter
        Map<String, Object> values() {
            return values;
        }

        @JsonAnySetter
        void put(String key, Object value) {
            values.put(key, value);
        }
    }

    /** Has the shape of a generated union, with a variant of type {@code any}. */
    record Union(@JsonValue Base value) {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
    @JsonSubTypes(@JsonSubTypes.Type(AnyWrapper.class))
    interface Base {}

    @JsonTypeName("any")
    record AnyWrapper(@JsonProperty("any") Object value) implements Base {
        @JsonProperty("type")
        String type() {
            return "any";
        }
    }
}
