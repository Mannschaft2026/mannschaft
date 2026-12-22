package com.mannschaft.app.auth.service;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 通常 Spring では管理処理を拒否し、専用接続では MySQL 側の停止状態を毎回照合する。 */
@Component
final class UserEmailRotationQuiescence {
    private final JdbcTemplate jdbc;

    UserEmailRotationQuiescence() {
        this.jdbc = null;
    }

    UserEmailRotationQuiescence(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void requireStopped() {
        if (jdbc == null) throw new IllegalStateException("メール writer の停止を証明できません");
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            requireProcessVisibility(connection);
            try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                    "SELECT @@GLOBAL.offline_mode = 1 AND @@GLOBAL.event_scheduler IN ('OFF', 'DISABLED') "
                            + "AND NOT EXISTS (SELECT 1 FROM information_schema.PROCESSLIST "
                            + "WHERE ID <> CONNECTION_ID())")) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new IllegalStateException("メール writer の停止を証明できません");
                }
            }
            return null;
        });
    }

    static void requireProcessVisibility(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SHOW GRANTS FOR CURRENT_USER")) {
            while (rows.next()) {
                String grant = rows.getString(1);
                int end = grant.indexOf(" ON *.* ");
                if (end < 0 || !grant.startsWith("GRANT ")) continue;
                String privileges = grant.substring(6, end);
                if ("ALL PRIVILEGES".equals(privileges)
                        || Arrays.asList(privileges.split(", ")).contains("PROCESS")) return;
            }
        }
        throw new IllegalStateException("メール writer の全接続を確認する権限がありません");
    }
}
