package com.smartdesk.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SmartDeskApplication {

    public static void main(String[] args) {
        SpringApplication.run(SmartDeskApplication.class, args);
    }
}
