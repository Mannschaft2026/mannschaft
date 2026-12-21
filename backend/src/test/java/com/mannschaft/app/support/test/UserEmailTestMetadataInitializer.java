package com.mannschaft.app.support.test;

import com.mannschaft.app.auth.service.UserEmailKeySet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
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
    public void run(ApplicationArguments args) throws IOException {
        // 状態表と操作表は JDBC が管理する。Flyway を使わない試験でも実 DDL を共有する。
        var migration = new ClassPathResource(
                "db/migration/V305.20261220000000__add_user_email_protection_columns.sql");
        String ddl = migration.getContentAsString(StandardCharsets.UTF_8);
        installTable(ddl, "user_email_key_metadata");
        installTable(ddl, "user_email_rotation_operations");

        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM user_email_key_metadata", Long.class);
        if (count != null && count == 0) {
            jdbc.update("INSERT INTO user_email_key_metadata (singleton_key, lookup_key_check, active_slot, "
                            + "active_key_id, migration_state, migration_epoch) VALUES (1, ?, 'A', ?, 'SINGLE', 0)",
                    keys.current("users.email.lookup-key-check:v1"), keys.currentId());
        }
    }

    private void installTable(String ddl, String tableName) {
        String prefix = "CREATE TABLE " + tableName + " (";
        int start = ddl.indexOf(prefix);
        int end = ddl.indexOf(';', start);
        if (start < 0 || end < 0) {
            throw new IllegalStateException("メール照合のテーブル定義を取得できません: " + tableName);
        }
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + ddl.substring(start + "CREATE TABLE ".length(), end));
    }
}
