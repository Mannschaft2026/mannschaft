package com.mannschaft.app.auth.service;

/** Spring 管理外の試験用 JDBC fixture も同じ明示鍵を参照する。 */
public final class UserEmailKeySetHolder {
    private static volatile UserEmailKeySet instance;

    private UserEmailKeySetHolder() { }

    static void set(UserEmailKeySet keySet) {
        instance = keySet;
    }

    public static UserEmailKeySet get() {
        if (instance == null) throw new IllegalStateException("メール照合鍵が初期化されていません");
        return instance;
    }
}
