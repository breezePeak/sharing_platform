package com.siwei;

import com.siwei.config.EmbeddedLocalConfig;
import com.siwei.transfer.RuleDirectoryPreflight;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class App {
    @org.springframework.context.annotation.Bean
    java.time.Clock clock() { return java.time.Clock.systemUTC(); }

    public static void main(String[] args) {
        boolean preflight = Arrays.asList(args).contains("--directory-preflight");
        var application = new SpringApplication(preflight ? RuleDirectoryPreflight.class : App.class);
        if (preflight) application.setWebApplicationType(WebApplicationType.NONE);
        EmbeddedLocalConfig.configure(application);
        var context = application.run(args);
        if (preflight) context.close();
    }
}
