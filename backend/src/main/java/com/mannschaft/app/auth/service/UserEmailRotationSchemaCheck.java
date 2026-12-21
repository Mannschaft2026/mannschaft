package com.mannschaft.app.auth.service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;

/** 昇格前に対象 DB の実際の列・一意制約を照合する。 */
public final class UserEmailRotationSchemaCheck {
    private UserEmailRotationSchemaCheck() { }

    /** 現行列と予備列の NULL 属性と単列一意制約を確認する。 */
    public static void requireSingleSlot(Connection connection, UserEmailLookup.Slot active) throws SQLException {
        requireSlotConstraint(connection, active, false);
        requireSlotConstraint(connection, active.other(), true);
    }

    public static void requireActivatedSlots(Connection connection, UserEmailLookup.Slot active, boolean pendingNullable)
            throws SQLException {
        requireSlotConstraint(connection, active, false);
        requireSlotConstraint(connection, active.other(), pendingNullable);
    }

    static void requireNextConstraint(Connection connection) throws SQLException {
        requireSlotConstraint(connection, UserEmailLookup.Slot.B, false);
    }

    static void requireBeforeDdlConstraint(Connection connection) throws SQLException {
        requireSlotConstraint(connection, UserEmailLookup.Slot.B, true);
    }

    static boolean isNullable(Connection connection, UserEmailLookup.Slot slot) throws SQLException {
        String column = slot.column();
        try (var statement = connection.prepareStatement(
                "SELECT IS_NULLABLE, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'users' AND COLUMN_NAME = ?")) {
            statement.setString(1, column);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || !"varchar".equals(rows.getString(2)) || rows.getLong(3) != 64) {
                    throw new IllegalStateException("メール照合列の型が確認できません");
                }
                return "YES".equals(rows.getString(1));
            }
        }
    }

    static void requireSlotConstraint(Connection connection, UserEmailLookup.Slot slot, boolean nullable)
            throws SQLException {
        String column = slot.column();
        if (isNullable(connection, slot) != nullable) {
            throw new IllegalStateException(nullable ? "メール照合列の DDL 前の状態が一致しません"
                    : "メール照合列の NOT NULL が確認できません");
        }
        // index 名だけでは不十分。列数、列名、非一意フラグと prefix の有無を一組で検査する。
        try (var statement = connection.prepareStatement(
                "SELECT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND TABLE_NAME = 'users' GROUP BY INDEX_NAME "
                        + "HAVING COUNT(*) = 1 AND MIN(NON_UNIQUE) = 0 "
                        + "AND MIN(COLUMN_NAME = ?) = 1 AND MIN(SUB_PART IS NULL) = 1")) {
            statement.setString(1, column);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("メール照合列の単列 UNIQUE が確認できません");
            }
        }
    }
}
