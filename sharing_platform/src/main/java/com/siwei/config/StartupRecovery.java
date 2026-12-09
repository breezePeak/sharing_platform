package com.siwei.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.siwei.endpoint.EndpointService;
import com.siwei.transfer.PullStore;
import com.siwei.transfer.RuleDirectoryMigration;
import javax.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class StartupRecovery {
    private final PullStore db;
    private final EndpointService endpoints;
    private final RuleDirectoryMigration directories;
    private final TransactionTemplate transaction;
    private final boolean dispatch;
    private final Iterable<JsonNode> passwordUpgrades;
    public StartupRecovery(PullStore db, EndpointService endpoints, RuleDirectoryMigration directories,
                           PlatformTransactionManager manager, Environment environment) {
        this.db = db; this.transaction = new TransactionTemplate(manager);
        this.endpoints = endpoints;
        this.directories = directories;
        dispatch = environment.getProperty("platform.recovery.dispatch-enabled", Boolean.class, true);
        passwordUpgrades = EmbeddedLocalConfig.passwordUpgrades(environment);
    }

    @PostConstruct
    void recover() {
        transaction.executeWithoutResult(status -> {
            // Imports and credential rotations must see each other's committed results.
            db.one("SELECT name FROM platform_metadata WHERE name='platform' FOR UPDATE");
            directories.run(false);
            for (var row : passwordUpgrades) {
                db.update("UPDATE endpoint_revision SET password_secret=? WHERE id=? AND secret=? AND auth='PASSWORD' AND password_secret IS NULL",
                        row.required("converted").textValue(), row.required("id").textValue(), row.required("original").textValue());
            }
            endpoints.rewrapCredentials();
            if (dispatch) {
                db.wakeLegacyHashTasks();
                db.releaseSchedulerCallbackWaits();
            }
        });
    }
}
