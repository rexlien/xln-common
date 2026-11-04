package xln.common.annotation;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.stereotype.Component;

@Component
public class EnvironmentCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {

        String enable = System.getenv("XLN_ENVCOND_ENABLE");
        if(enable == null || !enable.equals("true")) {
            return true;
        }

        if(metadata instanceof AnnotationMetadata && isLegacyReadingVisitor(metadata)) {

            AnnotationMetadata visitor = (AnnotationMetadata)metadata;
            String clazzName = visitor.getClassName();
            String env = System.getenv(clazzName);
            if(env != null && env.equals("true")) {
                return true;
            }
            return false;
        }

        return true;
    }

    private boolean isLegacyReadingVisitor(AnnotatedTypeMetadata metadata) {
        // The old gate only matched this retired visitor, not ordinary ASM or reflection metadata.
        for (Class<?> type = metadata.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("org.springframework.core.type.classreading.AnnotationMetadataReadingVisitor")) {
                return true;
            }
        }
        return false;
    }
}
