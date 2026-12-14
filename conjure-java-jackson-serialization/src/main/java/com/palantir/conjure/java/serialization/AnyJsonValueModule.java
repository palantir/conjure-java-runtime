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

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.core.Base64Variant;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.util.JsonGeneratorDelegate;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.NopAnnotationIntrospector;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;

/**
 * Jackson module for binary formats such as Smile and CBOR that writes Conjure {@code any} values, which are declared
 * as {@link Object}, as the encoding of their JSON value. Readers of an {@code any} then see the same values whichever
 * encoding was used. For example a UUID inside an {@code any} is written as its string rather than as 16 bytes, which
 * a reader without a type can't tell apart from other binary. Typed values, including typed UUIDs, are unchanged.
 *
 * <p>The module applies to properties and {@code @JsonValue} accessors whose declared type is {@link Object}, or a
 * container or optional of it. Values held by a {@link JsonAnyGetter}, such as unknown union variants, are unchanged.
 * Jackson doesn't consult the module for a root value, so when {@link #isAny(JavaType)} is true for the root type,
 * write it to a generator from {@link #jsonValueGenerator(JsonGenerator)}.
 */
public final class AnyJsonValueModule extends SimpleModule {

    public AnyJsonValueModule() {
        super(AnyJsonValueModule.class.getCanonicalName());
    }

    @Override
    public void setupModule(SetupContext context) {
        super.setupModule(context);
        // Appended, so a serializer configured explicitly on a property still takes precedence.
        context.appendAnnotationIntrospector(new AnyIntrospector());
    }

    /** Returns whether values of the declared type are {@code any} values: {@link Object}, or containers of it. */
    public static boolean isAny(JavaType type) {
        JavaType current = type;
        while (current.isContainerType() || current.isReferenceType()) {
            current = current.getContentType();
        }
        return current.isJavaLangObject();
    }

    /** Returns a generator that writes every value as the encoding of its JSON value. */
    public static JsonGenerator jsonValueGenerator(JsonGenerator generator) {
        return generator instanceof JsonValueGenerator ? generator : new JsonValueGenerator(generator);
    }

    private static final class AnyIntrospector extends NopAnnotationIntrospector {
        private static final long serialVersionUID = 1L;

        @Override
        public Object findSerializer(Annotated annotated) {
            return annotated instanceof AnnotatedMember
                            && isAny(annotated.getType())
                            && !annotated.hasAnnotation(JsonAnyGetter.class)
                    ? JsonValueSerializer.INSTANCE
                    : null;
        }
    }

    private static final class JsonValueSerializer extends JsonSerializer<Object> {
        private static final JsonValueSerializer INSTANCE = new JsonValueSerializer();

        @Override
        public void serialize(Object value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            provider.defaultSerializeValue(value, jsonValueGenerator(generator));
        }

        @Override
        public void serializeWithType(
                Object value, JsonGenerator generator, SerializerProvider provider, TypeSerializer typeSerializer)
                throws IOException {
            provider.findValueSerializer(value.getClass())
                    .serializeWithType(value, jsonValueGenerator(generator), provider, typeSerializer);
        }

        @Override
        public boolean isEmpty(SerializerProvider provider, Object value) {
            // Lets @JsonInclude leave out an empty optional or collection, as it would without this serializer.
            try {
                return value == null
                        || provider.findValueSerializer(value.getClass()).isEmpty(provider, value);
            } catch (IOException e) {
                return false;
            }
        }
    }

    /**
     * Writes values as the encoding of the tokens JSON would contain, so they read back as JSON's values: binary as
     * base64 strings (which also makes UUID serializers write strings), non-finite numbers as strings, floats as the
     * doubles their JSON text parses to, and decimals and big integers as JSON's number types.
     */
    private static final class JsonValueGenerator extends JsonGeneratorDelegate {

        JsonValueGenerator(JsonGenerator delegate) {
            // Route writeObject and copy methods through this generator so the values they write are converted too.
            super(delegate, false);
        }

        @Override
        public boolean canWriteBinaryNatively() {
            return false;
        }

        @Override
        public void writeBinary(Base64Variant variant, byte[] data, int offset, int len) throws IOException {
            byte[] bytes = offset == 0 && len == data.length ? data : Arrays.copyOfRange(data, offset, offset + len);
            writeString(variant.encode(bytes));
        }

        @Override
        public int writeBinary(Base64Variant variant, InputStream data, int length) throws IOException {
            byte[] bytes = length < 0 ? data.readAllBytes() : data.readNBytes(length);
            if (length >= 0 && bytes.length != length) {
                throw new EOFException("Expected " + length + " bytes but read " + bytes.length);
            }
            writeBinary(variant, bytes, 0, bytes.length);
            return bytes.length;
        }

        @Override
        public void writeEmbeddedObject(Object object) throws IOException {
            if (object instanceof byte[] bytes) {
                writeBinary(bytes);
            } else {
                super.writeEmbeddedObject(object);
            }
        }

        @Override
        public void writeNumber(float value) throws IOException {
            if (Float.isFinite(value)) {
                // JSON writes the float's shortest text, which parses to this double rather than the widened float.
                delegate.writeNumber(Double.parseDouble(Float.toString(value)));
            } else {
                writeString(Float.toString(value));
            }
        }

        @Override
        public void writeNumber(double value) throws IOException {
            if (Double.isFinite(value)) {
                delegate.writeNumber(value);
            } else {
                writeString(Double.toString(value));
            }
        }

        @Override
        public void writeNumber(BigDecimal value) throws IOException {
            if (value == null) {
                writeNull();
            } else if (value.scale() == 0) {
                // JSON writes these without a decimal point or exponent, so they read back as integers.
                writeNumber(value.toBigInteger());
            } else {
                delegate.writeNumber(value.doubleValue());
            }
        }

        @Override
        public void writeNumber(BigInteger value) throws IOException {
            if (value == null) {
                writeNull();
            } else if (value.bitLength() < Integer.SIZE) {
                delegate.writeNumber(value.intValue());
            } else if (value.bitLength() < Long.SIZE) {
                delegate.writeNumber(value.longValue());
            } else {
                delegate.writeNumber(value);
            }
        }

        @Override
        public void writeArray(double[] array, int offset, int length) throws IOException {
            writeStartArray(array, length);
            for (int i = offset; i < offset + length; i++) {
                writeNumber(array[i]);
            }
            writeEndArray();
        }
    }
}
