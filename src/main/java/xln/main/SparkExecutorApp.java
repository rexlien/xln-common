package xln.main;

import org.springframework.context.ConfigurableApplicationContext;

public class SparkExecutorApp {


    public static volatile ConfigurableApplicationContext context = null;

    public static <T> T getBean(Class<T> clazz) {
        return context.getBean(clazz);
    }

}
