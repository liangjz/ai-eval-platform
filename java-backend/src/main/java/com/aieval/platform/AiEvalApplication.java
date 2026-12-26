package com.aieval.platform;

import com.aieval.platform.config.AppProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(AppProperties.class)
public class AiEvalApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiEvalApplication.class, args);
    }
}
