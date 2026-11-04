package xln.common.serializer;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.SerializerFactory;
import tools.jackson.databind.ser.std.StdSerializer;
import tools.jackson.module.kotlin.KotlinFeature;
import tools.jackson.module.kotlin.KotlinModule;
import tools.jackson.module.scala.DefaultScalaModule;
import org.springframework.cache.support.NullValue;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.lang.Nullable;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;


/**
 * Jackson 3 implementation retaining the historical V2 typing policy and Redis encoding.
 */
public class GenericJackson2JsonRedisSerializerV2 implements RedisSerializer<Object> {

    static private final byte[] EMPTY_ARRAY = new byte[0];
    static private boolean isEmpty(@Nullable byte[] data) {
        return (data == null || data.length == 0);
    }
    private final ObjectMapper mapper;

    /**
     * Creates {@link org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer} and configures {@link ObjectMapper} for default typing.
     */
    public GenericJackson2JsonRedisSerializerV2() {
        this((String) null);
    }

    /**
     * Creates {@link org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer} and configures {@link ObjectMapper} for default typing using the
     * given {@literal name}. In case of an {@literal empty} or {@literal null} String the default
     * {@link JsonTypeInfo.Id#CLASS} will be used.
     *
     * @param classPropertyTypeName Name of the JSON property holding type information. Can be {@literal null}.
     */
    public GenericJackson2JsonRedisSerializerV2(@Nullable String classPropertyTypeName) {

        // Preserve the original byte writer, primitive-null coercion and Kotlin module defaults.
        this(JsonMapper.builder()
                .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
                .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .addModule(new SimpleModule().addSerializer(new NullValueSerializer(classPropertyTypeName)))
                .addModule(new KotlinModule.Builder()
                        .disable(KotlinFeature.StrictNullChecks)
                        .disable(KotlinFeature.SingletonSupport).build())
                .addModule(new DefaultScalaModule())
                .setDefaultTyping(Utils.createJsonCompliantResolverBuilder(
                        StringUtils.hasText(classPropertyTypeName) ? DefaultTyping.NON_FINAL
                                : DefaultTyping.OBJECT_AND_NON_CONCRETE,
                        StringUtils.hasText(classPropertyTypeName) ? classPropertyTypeName : "@class"))
                .build());
    }

    /**
     * Setting a custom-configured {@link ObjectMapper} is one way to take further control of the JSON serialization
     * process. For example, an extended {@link SerializerFactory} can be configured that provides custom serializers for
     * specific types.
     *
     * @param mapper must not be {@literal null}.
     */
    public GenericJackson2JsonRedisSerializerV2(ObjectMapper mapper) {

        Assert.notNull(mapper, "ObjectMapper must not be null!");
        this.mapper = mapper;
    }

    /*
     * (non-Javadoc)
     * @see org.springframework.data.redis.serializer.RedisSerializer#serialize(java.lang.Object)
     */
    @Override
    public byte[] serialize(@Nullable Object source) throws SerializationException {

        if (source == null) {
            return EMPTY_ARRAY;
        }
        try {
            return mapper.writeValueAsBytes(source);
        } catch (JacksonException e) {
            throw new SerializationException("Could not write JSON: " + e.getMessage(), e);
        }
    }

    /*
     * (non-Javadoc)
     * @see org.springframework.data.redis.serializer.RedisSerializer#deserialize(byte[])
     */
    @Override
    public Object deserialize(@Nullable byte[] source) throws SerializationException {
        return deserialize(source, Object.class);
    }

    /**
     * @param source can be {@literal null}.
     * @param type must not be {@literal null}.
     * @return {@literal null} for empty source.
     * @throws SerializationException
     */
    @Nullable
    public <T> T deserialize(@Nullable byte[] source, Class<T> type) throws SerializationException {

        Assert.notNull(type,
                "Deserialization type must not be null! Pleaes provide Object.class to make use of Jackson2 default typing.");

        if (isEmpty(source)) {
            return null;
        }

        try {
            return mapper.readValue(source, type);
        } catch (Exception ex) {
            throw new SerializationException("Could not read JSON: " + ex.getMessage(), ex);
        }
    }

    /**
     * {@link StdSerializer} adding class information required by default typing. This allows de-/serialization of
     * {@link NullValue}.
     *
     * @author Christoph Strobl
     * @since 1.8
     */
    private static class NullValueSerializer extends StdSerializer<NullValue> {

        private static final long serialVersionUID = 1999052150548658808L;
        private final String classIdentifier;

        /**
         * @param classIdentifier can be {@literal null} and will be defaulted to {@code @class}.
         */
        NullValueSerializer(@Nullable String classIdentifier) {

            super(NullValue.class);
            this.classIdentifier = StringUtils.hasText(classIdentifier) ? classIdentifier : "@class";
        }

        /*
         * (non-Javadoc)
         * @see StdSerializer#serialize(Object, JsonGenerator, SerializationContext)
         */
        @Override
        public void serialize(NullValue value, JsonGenerator jgen, SerializationContext provider)
                throws JacksonException {

            jgen.writeStartObject();
            jgen.writeStringProperty(classIdentifier, NullValue.class.getName());
            jgen.writeEndObject();
        }
    }
}
