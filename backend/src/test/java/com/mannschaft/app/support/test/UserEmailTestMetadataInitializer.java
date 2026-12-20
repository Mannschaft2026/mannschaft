package com.mannschaft.app.support.test;

import com.mannschaft.app.auth.service.UserEmailKeySet;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Flyway 無効・Hibernate スキーマ生成を使うテスト専用の初期状態。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@Profile("test")
@ConditionalOnProperty(name = "spring.flyway.enabled", havingValue = "false")
public class UserEmailTestMetadataInitializer implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final UserEmailKeySet keys;

    public UserEmailTestMetadataInitializer(JdbcTemplate jdbc, UserEmailKeySet keys) {
        this.jdbc = jdbc;
        this.keys = keys;
    }

    @Override
    public void run(ApplicationArguments args) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM user_email_key_metadata", Long.class);
        if (count != null && count == 0) {
            jdbc.update("INSERT INTO user_email_key_metadata (singleton_key, lookup_key_check, active_slot, "
                            + "active_key_id, migration_state, migration_epoch) VALUES (1, ?, 'A', ?, 'SINGLE', 0)",
                    keys.current("users.email.lookup-key-check:v1"), keys.currentId());
        }
    }
}
