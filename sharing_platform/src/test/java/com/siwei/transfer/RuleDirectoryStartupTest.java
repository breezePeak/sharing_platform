package com.siwei.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RuleDirectoryStartupTest {
    @Test
    void normalStartupDoesNotRegisterDirectoryPreflight() {
        new ApplicationContextRunner()
                .withUserConfiguration(RuleDirectoryMigration.class)
                .withBean(DataSource.class, () -> mock(DataSource.class))
                .withBean(PullSettings.class)
                .withBean(ObjectMapper.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(RuleDirectoryMigration.class);
                    assertThat(context).doesNotHaveBean(ApplicationRunner.class);
                });
    }
}
