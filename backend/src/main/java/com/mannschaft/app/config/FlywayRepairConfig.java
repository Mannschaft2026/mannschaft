package com.mannschaft.app.config;

import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.auth.service.UserEmailKeySet;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Flyway の起動戦略。メール移行は旧版の停止と検算を明示してから切り替える。 */
@Configuration
public class FlywayRepairConfig {
    @Bean
    public FlywayMigrationStrategy flywayMigrationStrategy(EncryptionService encryptionService,
            UserEmailKeySet emailKeys, @Value("${mannschaft.email-migration.phase:}") String phase) {
        return flyway -> {
            boolean prepare = "prepare".equals(phase);
            boolean cutover = "cutover".equals(phase);
            if (!phase.isEmpty() && !prepare && !cutover) {
                throw new IllegalStateException("メール移行段階は prepare または cutover を指定してください");
            }
            ShiftBudgetClosePeriodPreflight.check(flyway);
            try (Connection connection = flyway.getConfiguration().getDataSource().getConnection();
                 Statement lock = connection.createStatement()) {
                try (ResultSet result = lock.executeQuery("SELECT GET_LOCK('mannschaft_user_email_migration', 60)")) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new IllegalStateException("メール移行ロックを取得できません");
                    }
                }
                try {
                    boolean fresh = UserEmailMigration.isEmpty(connection);
                    boolean old = UserEmailMigration.hasOldColumn(connection);
                    if ((prepare || cutover) && !old) {
                        throw new IllegalStateException("保守移行には旧メール列のある既存DBが必要です");
                    }
                    if (UserEmailMigration.hasKeyMetadata(connection)) {
                        UserEmailMigration.verifyKey(connection, emailKeys, prepare);
                    }
                    if (old && !prepare && !cutover) {
                        throw new IllegalStateException("メール移行には旧版停止後の prepare と cutover が必要です");
                    }
                    flyway.repair();
                    flyway.migrate();
                    UserEmailMigration.verifyKey(connection, emailKeys, fresh || prepare);
                    if (!fresh && !old && UserEmailMigration.hasOldColumn(connection)) {
                        throw new IllegalStateException("既存スキーマのメール移行には明示的な準備が必要です");
                    }
                    if (fresh) {
                        UserEmailMigration.run(connection, encryptionService, emailKeys, true, false);
                        UserEmailMigration.run(connection, encryptionService, emailKeys, false, true);
                    } else if (prepare) {
                        UserEmailMigration.run(connection, encryptionService, emailKeys, true, false);
                        throw new IllegalStateException("メール移行の準備が完了しました。検算と cutover が必要です");
                    } else if (cutover) {
                        UserEmailMigration.run(connection, encryptionService, emailKeys, false, true);
                        throw new IllegalStateException("メール移行の切替が完了しました。移行段階の指定を外してください");
                    }
                } finally {
                    lock.execute("SELECT RELEASE_LOCK('mannschaft_user_email_migration')");
                }
            } catch (SQLException e) {
                throw new IllegalStateException("メール移行のDB処理に失敗しました", e);
            }
        };
    }
}
