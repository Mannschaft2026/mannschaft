package com.mannschaft.app.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;

/** 旧照合鍵の DB アカウントに書込み権・残存接続・再接続経路がないことを確認する。 */
public final class UserEmailRotationCoordinator {
    /**
     * 切断・ログイン拒否・KILL された接続が PROCESSLIST から消えるまで待つ上限。
     * MySQL はクライアントへ切断やエラーを返した後にサーバー側のスレッドを片付けるため、
     * 片付け途中のスレッドが同じ USER のまま一瞬残る（負荷が高いほど長い）。
     */
    static final Duration DEFAULT_DISCONNECT_GRACE = Duration.ofSeconds(3);
    private static final long POLL_INTERVAL_MILLIS = 50;

    private UserEmailRotationCoordinator() { }

    public static void requireOldWriterStopped(Connection connection, String oldUser, String oldHost) throws SQLException {
        requireOldWriterStopped(connection, oldUser, oldHost, DEFAULT_DISCONNECT_GRACE);
    }

    static void requireOldWriterStopped(Connection connection, String oldUser, String oldHost, Duration disconnectGrace)
            throws SQLException {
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
        requireNoOldWriterSession(connection, oldUser, disconnectGrace);
        if (!locked) {
            throw new IllegalStateException("旧 writer の再接続が可能です");
        }
    }

    /** 現行版専用の主体と管理接続以外に、接続可能な DB アカウントが残っていないことを確認する。 */
    public static void requireWriterFleet(Connection connection, String writer, String host) throws SQLException {
        if (writer == null || !writer.matches("[A-Za-z0-9_$.-]{1,32}")
                || host == null || !host.matches("[A-Za-z0-9.%:_-]{1,255}")) {
            throw new IllegalArgumentException("現行 writer の識別子が不正です");
        }
        String schema = connection.getCatalog();
        if (schema == null || !schema.matches("[A-Za-z0-9_]{1,64}")) {
            throw new IllegalStateException("メール照合の対象スキーマを確認できません");
        }
        String currentAccount;
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT CURRENT_USER()")) {
            if (!rows.next()) throw new IllegalStateException("メール照合の管理主体を確認できません");
            currentAccount = rows.getString(1);
        }
        if (currentAccount.equals(writer + "@" + host)) {
            throw new IllegalStateException("メール writer と管理アカウントを分離する必要があります");
        }
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                "SELECT User, Host FROM mysql.user WHERE account_locked = 'N'")) {
            boolean writerFound = false;
            while (rows.next()) {
                String account = rows.getString(1) + "@" + rows.getString(2);
                if (account.equals(writer + "@" + host)) writerFound = true;
                else if (!account.equals(currentAccount)) {
                    throw new IllegalStateException("想定外の接続可能な DB アカウントが残っています");
                }
            }
            if (!writerFound) throw new IllegalStateException("現行 writer の登録済みアカウントを確認できません");
        }
        // 部分 REVOKE が無効の MySQL では、DB スコープの "_" はエスケープなしだとワイルドカードになる。
        boolean literalGrants;
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT @@GLOBAL.partial_revokes")) {
            if (!rows.next()) throw new IllegalStateException("DB 権限のスコープ設定を確認できません");
            literalGrants = rows.getBoolean(1);
        }
        String grantSchema = literalGrants ? schema : schema.replace("_", "\\_");
        String scope = " ON " + (char) 96 + grantSchema + (char) 96 + ".";
        boolean schemaGrant = false;
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                "SHOW GRANTS FOR '" + writer + "'@'" + host + "'")) {
            while (rows.next()) {
                String grant = rows.getString(1);
                if (grant.startsWith("GRANT USAGE ON *.* TO ") && !grant.contains("WITH GRANT OPTION")) continue;
                if (!grant.startsWith("GRANT ") || !grant.contains(scope) || grant.contains("WITH GRANT OPTION")) {
                    throw new IllegalStateException("現行 writer にスキーマ外の権限またはロールがあります");
                }
                schemaGrant = true;
            }
        }
        if (!schemaGrant) throw new IllegalStateException("現行 writer のスキーマ権限を確認できません");
    }

    /**
     * 旧 writer のスレッドが PROCESSLIST から消えたことを確認する。1件でも見えている間は通さない。
     * 切断済みで片付け途中のスレッドは生きた接続と見分けられない（close 直後は Sleep のまま残る）ため、
     * 上限まで消えるのを待ち、それでも残る接続を残存接続として拒否する。
     */
    private static void requireNoOldWriterSession(Connection connection, String oldUser, Duration grace)
            throws SQLException {
        long deadline = System.nanoTime() + grace.toNanos();
        try (PreparedStatement s = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE USER = ?")) {
            s.setString(1, oldUser);
            while (true) {
                try (ResultSet r = s.executeQuery()) {
                    r.next();
                    if (r.getLong(1) == 0) return;
                }
                if (System.nanoTime() - deadline >= 0) {
                    throw new IllegalStateException("旧 writer の接続が残っています");
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("旧 writer の接続確認が中断されました", e);
                }
            }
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
