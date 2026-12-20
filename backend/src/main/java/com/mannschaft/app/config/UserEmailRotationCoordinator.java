package com.mannschaft.app.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

/** 旧照合鍵の DB アカウントに書込み権・残存接続・再接続経路がないことを確認する。 */
public final class UserEmailRotationCoordinator {
    private UserEmailRotationCoordinator() { }

    public static void requireOldWriterStopped(Connection connection, String oldUser, String oldHost) throws SQLException {
        if (oldUser == null || !oldUser.matches("[A-Za-z0-9_$.-]{1,32}")
                || oldHost == null || !oldHost.matches("[A-Za-z0-9.%:_-]{1,255}")) {
            throw new IllegalArgumentException("旧 writer の識別子が不正です");
        }
        requireProcessVisibility(connection);
        boolean accountExists = false;
        boolean locked = false;
        try (PreparedStatement s = connection.prepareStatement("SELECT Host, account_locked FROM mysql.user WHERE User = ?")) {
            s.setString(1, oldUser);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) {
                    accountExists = true;
                    locked = "Y".equals(r.getString(2));
                    if (!oldHost.equals(r.getString(1)) || r.next()) {
                        throw new IllegalStateException("旧 writer の想定外の同名アカウントが残っています");
                    }
                }
            }
        }
        if (!accountExists) {
            throw new IllegalStateException("旧 writer の登録済みアカウントを確認できません");
        }
        // 識別子を厳格な許可文字で検証済み。SHOW GRANTS は識別子を束縛できない。
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery(
                "SHOW GRANTS FOR '" + oldUser + "'@'" + oldHost + "'")) {
            while (r.next()) {
                String grant = r.getString(1);
                int on = grant.indexOf(" ON ");
                String privileges = on < 0 ? "" : grant.substring(0, on);
                // ロール付与や解析できない権限は、書込みを持ち得るため拒否する。
                if (!"GRANT USAGE".equals(privileges) && !"GRANT SELECT".equals(privileges)) {
                    throw new IllegalStateException("旧 writer の書込み権限またはロールが残っています");
                }
            }
        }
        try (PreparedStatement s = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE USER = ?")) {
            s.setString(1, oldUser);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                if (r.getLong(1) != 0) throw new IllegalStateException("旧 writer の接続が残っています");
            }
        }
        if (!locked) {
            throw new IllegalStateException("旧 writer の再接続が可能です");
        }
    }

    private static void requireProcessVisibility(Connection connection) throws SQLException {
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("SHOW GRANTS FOR CURRENT_USER")) {
            while (r.next()) {
                String grant = r.getString(1);
                int on = grant.indexOf(" ON *.* ");
                if (on < 0 || !grant.startsWith("GRANT ")) continue;
                String privileges = grant.substring(6, on);
                if ("ALL PRIVILEGES".equals(privileges)
                        || Arrays.stream(privileges.split(", ")).anyMatch("PROCESS"::equals)) return;
            }
        }
        throw new IllegalStateException("旧 writer の接続を確認する権限がありません");
    }
}
