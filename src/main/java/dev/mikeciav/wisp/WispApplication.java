package dev.mikeciav.wisp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class WispApplication {

    public static void main(String[] args) {
        SpringApplication.run(WispApplication.class, args);
    }
}
