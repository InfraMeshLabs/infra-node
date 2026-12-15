package com.inframesh.node.enums;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.BeanDeserializerFactory;

import java.util.regex.Pattern;

/**
 * Reads the SDK's wire enums by name only (since 0.1.15, AU-14). A JSON number ({@code 1}) and a string that is a number
 * ({@code "1"}, {@code "-1"}, {@code " 2 "}) are rejected - Jackson's default would read them as the constant's position, which
 * is not part of the contract and changes when a value is added. Rejection is a {@code MismatchedInputException}, also for a
 * field that reads unknown names as {@code null}: a number never becomes {@code null} or a constant.
 * <p>
 * Everything else is Jackson's own enum deserializer, unchanged: names, {@code null} / missing fields, and the field's
 * {@code @JsonFormat} options such as {@code READ_UNKNOWN_ENUM_VALUES_AS_NULL}. Applied with {@code @JsonDeserialize} on each SDK
 * enum only - an application's {@code ObjectMapper} settings and its own enums are not changed.
 * <p>
 * Public only so that Jackson can create it; not an API to call.
 */
public final class WireEnumDeserializer extends ValueDeserializer<Object> {

    private static final Pattern NUMBER = Pattern.compile("\\s*[+-]?\\d+\\s*");

    private final ValueDeserializer<?> delegate;
    private final Class<?> enumType;

    public WireEnumDeserializer() {
        this(null, Object.class);
    }

    private WireEnumDeserializer(ValueDeserializer<?> delegate, Class<?> enumType) {
        this.delegate = delegate;
        this.enumType = enumType;
    }

    @Override
    public ValueDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
        JavaType type = ctxt.getContextualType();
        if (type == null && property != null) {
            type = property.getType().isContainerType() ? property.getType().getContentType() : property.getType();
        }
        if (type == null || !type.isEnumType()) {
            return this;
        }
        // Jackson's standard enum deserializer for this type (not this class again - the factory does not read @JsonDeserialize),
        // contextualized for this property so per-field @JsonFormat features keep working.
        ValueDeserializer<?> standard = BeanDeserializerFactory.instance.createEnumDeserializer(ctxt, type,
                ctxt.lazyIntrospectBeanDescriptionForCreation(type));
        return new WireEnumDeserializer(ctxt.handleSecondaryContextualization(standard, property, type), type.getRawClass());
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt) {
        if (p.hasToken(JsonToken.VALUE_NUMBER_INT) || p.hasToken(JsonToken.VALUE_NUMBER_FLOAT)
                || (p.hasToken(JsonToken.VALUE_STRING) && NUMBER.matcher(p.getString()).matches())) {
            return ctxt.reportInputMismatch(enumType,
                    "Cannot read %s from a number (%s): use the value's name", enumType.getSimpleName(), p.getString());
        }
        if (delegate == null) {
            return ctxt.reportInputMismatch(enumType, "No enum type to read");
        }
        return delegate.deserialize(p, ctxt);
    }

    @Override
    public Class<?> handledType() {
        return enumType;
    }
}
