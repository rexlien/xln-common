package xln.common.serializer;

import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.ConstructorDetector;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.impl.DefaultTypeResolverBuilder;
import tools.jackson.module.kotlin.KotlinFeature;
import tools.jackson.module.kotlin.KotlinModule;
import com.google.protobuf.Message;

public class Utils {

    public static final ConstructorDetector REST_REQUEST_CONSTRUCTOR_DETECTOR =
            ConstructorDetector.DEFAULT.withAllowImplicitWithDefaultConstructor(false);

    //create resolver that skip container type, which might break json.
    public static DefaultTypeResolverBuilder createJsonCompliantResolverBuilder(DefaultTyping deaultTyping) {
        return createJsonCompliantResolverBuilder(deaultTyping, "java_class");
    }

    public static DefaultTypeResolverBuilder createJsonCompliantResolverBuilder(DefaultTyping deaultTyping, String typePropertyKey) {
        // Keep the original acceptance of application class names within this resolver's typing policy.
        DefaultTypeResolverBuilder builder = new DefaultTypeResolverBuilder(
                BasicPolymorphicTypeValidator.builder().allowIfSubType(Object.class).build(),
                deaultTyping, typePropertyKey) {

            @Override
            public boolean useForType(JavaType t) {

                if(t.isTypeOrSubTypeOf(com.google.protobuf.Any.class)) {
                    return false;
                }
                else if(t.isTypeOrSubTypeOf(Message.class)){
                    return true;
                }

                return !t.isContainerType() && super.useForType(t);
            }
        };
        return builder;
    }

    public static ObjectMapper createObjectMapper() {

        return JsonMapper.builder()
                .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
                .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .addModule(new KotlinModule.Builder()
                        .disable(KotlinFeature.StrictNullChecks)
                        .disable(KotlinFeature.SingletonSupport).build())
                .setDefaultTyping(Utils.createJsonCompliantResolverBuilder(DefaultTyping.OBJECT_AND_NON_CONCRETE))
                .build();
    }
}
