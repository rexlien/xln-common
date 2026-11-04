package xln.main;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoReactiveAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;

@SpringBootApplication(exclude = {MongoAutoConfiguration.class,
        DataMongoAutoConfiguration.class, MongoReactiveAutoConfiguration.class},
        excludeName = "org.springframework.boot.quartz.autoconfigure.QuartzAutoConfiguration")
@ComponentScan
@ComponentScan(basePackages={"xln.common"})
public class XLNApplication {

    public static void main(String[] args) {

        SpringApplication.run(XLNApplication.class, args);

    }
}
