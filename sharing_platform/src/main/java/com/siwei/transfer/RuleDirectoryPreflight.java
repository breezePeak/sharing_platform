package com.siwei.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@ImportAutoConfiguration(DataSourceAutoConfiguration.class)
public class RuleDirectoryPreflight {
    @Bean
    ApplicationRunner directoryPreflight(DataSource dataSource, Environment environment) {
        var pulls = Binder.get(environment).bindOrCreate("platform.pulls", PullSettings.class);
        return args -> new RuleDirectoryMigration(dataSource, environment, pulls, new ObjectMapper()).run(true);
    }
}
