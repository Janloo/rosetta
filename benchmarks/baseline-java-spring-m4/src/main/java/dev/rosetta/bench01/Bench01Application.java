package dev.rosetta.bench01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class Bench01Application {

    public static void main(String[] args) {
        SpringApplication.run(Bench01Application.class, args);
    }
}
