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
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper;
import com.fasterxml.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.AnyGetterWriter;
import com.fasterxml.jackson.databind.ser.BeanPropertyWriter;
import com.fasterxml.jackson.databind.ser.BeanSerializerBuilder;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import com.fasterxml.jackson.databind.ser.ResolvableSerializer;
import com.fasterxml.jackson.databind.ser.std.JsonValueSerializer;
import com.fasterxml.jackson.databind.util.NameTransformer;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

/**
 * Jackson module for binary formats such as Smile and CBOR that writes Conjure {@code any} values, which are declared
 * as {@link Object}, as the encoding of their JSON value. Readers of an {@code any} then see the same values whichever
 * encoding was used. For example a UUID inside an {@code any} is written as its string rather than as 16 bytes, which
 * a reader without a type can't tell apart from other binary. Typed values, including typed UUIDs, are unchanged.
 *
 * <p>The module applies to properties and {@code @JsonValue} accessors whose declared type is {@link Object}, or a
 * container or optional of it. Jackson still serializes them as configured, including annotations on the property, and
 * only the tokens it writes change. Values held by a {@link JsonAnyGetter}, such as unknown union variants, are
 * unchanged. Jackson doesn't consult the module for a root value, so when {@link #isAny(JavaType)} is true for the root
 * type, write it to a generator from {@link #jsonValueGenerator(JsonGenerator)}.
 */
public final class AnyJsonValueModule extends SimpleModule {

    public AnyJsonValueModule() {
        super(AnyJsonValueModule.class.getCanonicalName());
        setSerializerModifier(new AnyModifier());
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

    private static final class AnyModifier extends BeanSerializerModifier {
        private static final long serialVersionUID = 1L;

        /**
         * Wraps properties once every module has changed them, since modules such as Jdk8Module replace the writers of
         * properties they handle.
         */
        @Override
        public BeanSerializerBuilder updateBuilder(
                SerializationConfig _config, BeanDescription _beanDesc, BeanSerializerBuilder builder) {
            List<BeanPropertyWriter> properties = builder.getProperties();
            // Views wrap writers, including AnyGetterWriter, so filtered writers follow the property at the same index.
            BeanPropertyWriter[] filtered = builder.getFilteredProperties();
            for (int i = 0; i < properties.size(); i++) {
                BeanPropertyWriter property = properties.get(i);
                if (property != null
                        && !(property instanceof AnyGetterWriter)
                        && !(property instanceof JsonValuePropertyWriter)
                        && isAny(property.getType())) {
                    properties.set(i, new JsonValuePropertyWriter(property));
                    if (filtered != null && filtered[i] != null) {
                        filtered[i] = new JsonValuePropertyWriter(filtered[i]);
                    }
                }
            }
            return builder;
        }

        @Override
        public JsonSerializer<?> modifySerializer(
                SerializationConfig _config, BeanDescription beanDesc, JsonSerializer<?> serializer) {
            if (!(serializer instanceof JsonValueSerializer)) {
                return serializer;
            }
            AnnotatedMember accessor = beanDesc.findJsonValueAccessor();
            return accessor != null && isAny(accessor.getType())
                    ? new JsonValueAccessorSerializer(serializer)
                    : serializer;
        }
    }

    /**
     * Delegates to the property's writer, which serializes the property as Jackson otherwise would, but to a
     * {@link JsonValueGenerator}. Delegating rather than copying keeps the behavior of writer subclasses, such as those
     * for {@code @JsonUnwrapped} properties and optionals.
     */
    private static final class JsonValuePropertyWriter extends BeanPropertyWriter {
        private static final long serialVersionUID = 1L;

        private final BeanPropertyWriter delegate;

        JsonValuePropertyWriter(BeanPropertyWriter delegate) {
            super(delegate);
            this.delegate = delegate;
        }

        @Override
        public BeanPropertyWriter rename(NameTransformer transformer) {
            return new JsonValuePropertyWriter(delegate.rename(transformer));
        }

        @Override
        public BeanPropertyWriter unwrappingWriter(NameTransformer unwrapper) {
            return new JsonValuePropertyWriter(delegate.unwrappingWriter(unwrapper));
        }

        @Override
        public void assignSerializer(JsonSerializer<Object> serializer) {
            super.assignSerializer(serializer);
            delegate.assignSerializer(serializer);
        }

        @Override
        public void assignNullSerializer(JsonSerializer<Object> serializer) {
            super.assignNullSerializer(serializer);
            delegate.assignNullSerializer(serializer);
        }

        @Override
        public void assignTypeSerializer(TypeSerializer typeSerializer) {
            super.assignTypeSerializer(typeSerializer);
            delegate.assignTypeSerializer(typeSerializer);
        }

        @Override
        public void setNonTrivialBaseType(JavaType type) {
            super.setNonTrivialBaseType(type);
            delegate.setNonTrivialBaseType(type);
        }

        @Override
        public void serializeAsField(Object bean, JsonGenerator generator, SerializerProvider provider)
                throws Exception {
            delegate.serializeAsField(bean, jsonValueGenerator(generator), provider);
        }

        @Override
        public void serializeAsOmittedField(Object bean, JsonGenerator generator, SerializerProvider provider)
                throws Exception {
            delegate.serializeAsOmittedField(bean, jsonValueGenerator(generator), provider);
        }

        @Override
        public void serializeAsElement(Object bean, JsonGenerator generator, SerializerProvider provider)
                throws Exception {
            delegate.serializeAsElement(bean, jsonValueGenerator(generator), provider);
        }

        @Override
        public void serializeAsPlaceholder(Object bean, JsonGenerator generator, SerializerProvider provider)
                throws Exception {
            delegate.serializeAsPlaceholder(bean, jsonValueGenerator(generator), provider);
        }

        @Override
        public void depositSchemaProperty(JsonObjectFormatVisitor visitor, SerializerProvider provider)
                throws JsonMappingException {
            delegate.depositSchemaProperty(visitor, provider);
        }
    }

    /** Serializes a {@code @JsonValue} accessor as Jackson otherwise would, writing to a {@link JsonValueGenerator}. */
    private static final class JsonValueAccessorSerializer extends JsonSerializer<Object>
            implements ContextualSerializer, ResolvableSerializer {
        private final JsonSerializer<Object> delegate;

        @SuppressWarnings("unchecked")
        JsonValueAccessorSerializer(JsonSerializer<?> delegate) {
            this.delegate = (JsonSerializer<Object>) delegate;
        }

        @Override
        public void serialize(Object value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            delegate.serialize(value, jsonValueGenerator(generator), provider);
        }

        @Override
        public void serializeWithType(
                Object value, JsonGenerator generator, SerializerProvider provider, TypeSerializer typeSerializer)
                throws IOException {
            delegate.serializeWithType(value, jsonValueGenerator(generator), provider, typeSerializer);
        }

        @Override
        public boolean isEmpty(SerializerProvider provider, Object value) {
            return delegate.isEmpty(provider, value);
        }

        @Override
        public Class<Object> handledType() {
            return delegate.handledType();
        }

        @Override
        public JsonSerializer<?> getDelegatee() {
            return delegate;
        }

        @Override
        public void acceptJsonFormatVisitor(JsonFormatVisitorWrapper visitor, JavaType type)
                throws JsonMappingException {
            delegate.acceptJsonFormatVisitor(visitor, type);
        }

        @Override
        public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property)
                throws JsonMappingException {
            return new JsonValueAccessorSerializer(provider.handleSecondaryContextualization(delegate, property));
        }

        @Override
        public void resolve(SerializerProvider provider) throws JsonMappingException {
            if (delegate instanceof ResolvableSerializer resolvable) {
                resolvable.resolve(provider);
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
