package com.mannschaft.app.auth.service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** 昇格前に対象 DB の実際の列・一意制約を照合する。 */
final class UserEmailRotationSchemaCheck {
    private UserEmailRotationSchemaCheck() { }

    static void requireNextConstraint(Connection connection) throws SQLException {
        requireSchema(connection, false);
    }

    static void requireBeforeDdlConstraint(Connection connection) throws SQLException {
        requireSchema(connection, true);
    }

    private static void requireSchema(Connection connection, boolean beforeDdl) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "SELECT IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND TABLE_NAME = 'users' AND COLUMN_NAME = 'email_lookup_next'")) {
            if (!rows.next() || !(beforeDdl ? "YES" : "NO").equals(rows.getString(1)) || rows.next()) {
                throw new IllegalStateException(beforeDdl ? "メール照合次列の DDL 前の状態が一致しません"
                        : "メール照合次列の NOT NULL が確認できません");
            }
        }
        // index 名だけでは不十分。列数、列名、非一意フラグと prefix の有無を一組で検査する。
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "SELECT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND TABLE_NAME = 'users' GROUP BY INDEX_NAME "
                        + "HAVING COUNT(*) = 1 AND MIN(NON_UNIQUE) = 0 "
                        + "AND MIN(COLUMN_NAME = 'email_lookup_next') = 1 AND MIN(SUB_PART IS NULL) = 1")) {
            if (!rows.next()) throw new IllegalStateException("メール照合次列の単列 UNIQUE が確認できません");
        }
    }
}
