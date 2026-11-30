package com.siwei;

import com.siwei.config.EmbeddedLocalConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class App {
    @org.springframework.context.annotation.Bean
    java.time.Clock clock() { return java.time.Clock.systemUTC(); }

    public static void main(String[] args) {
        var application = new SpringApplication(App.class);
        EmbeddedLocalConfig.configure(application);
        application.run(args);
    }
}
