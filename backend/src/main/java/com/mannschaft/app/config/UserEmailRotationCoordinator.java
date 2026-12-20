package com.mannschaft.app.config;

import java.sql.Connection;

/** 鍵移行の状態遷移。旧 writer の排除を検証できるまで開始を拒否する。 */
final class UserEmailRotationCoordinator {
    private UserEmailRotationCoordinator() { }

    static void beginDual(Connection connection, String oldUser, String oldHost,
            String pendingKeyId, String pendingKeyCheck) {
        // 状態遷移、writer 排除、epoch ロックの実装と試験が揃うまで fail closed とする。
        throw new IllegalStateException("メール照合鍵の二重書込み移行は未実装です");
    }
}
