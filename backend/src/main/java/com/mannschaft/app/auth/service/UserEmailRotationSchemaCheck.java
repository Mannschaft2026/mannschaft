package com.mannschaft.app.auth.service;

import java.sql.Connection;
import java.sql.SQLException;

/** 昇格前の実スキーマ検査。未実装の間は常に拒否する。 */
final class UserEmailRotationSchemaCheck {
    private UserEmailRotationSchemaCheck() { }

    static void requireNextConstraint(Connection connection) throws SQLException {
        throw new IllegalStateException("メール照合のスキーマ検査は未実装です");
    }
}
