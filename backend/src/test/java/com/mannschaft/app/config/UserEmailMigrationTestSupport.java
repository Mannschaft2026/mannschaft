package com.mannschaft.app.config;

import com.mannschaft.app.common.EncryptionService;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;

/** テスト専用 DB に通常起動と同じメール切替を適用する。 */
public final class UserEmailMigrationTestSupport {
    private UserEmailMigrationTestSupport() { }

    public static void cutoverFreshDatabase(Connection connection) throws SQLException {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        EncryptionService encryption = new EncryptionService(key, key);
        UserEmailMigration.run(connection, encryption, true, false);
        UserEmailMigration.run(connection, encryption, false, true);
    }
}
