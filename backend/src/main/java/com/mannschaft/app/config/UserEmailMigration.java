package com.mannschaft.app.config;

import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.auth.service.UserEmailKeySet;
import com.mannschaft.app.auth.service.UserEmailRotationSchemaCheck;
import com.mannschaft.app.auth.service.UserEmailRotationState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;

/** 旧版を停止した後のバックフィルと、別段階の検算・切替。 */
final class UserEmailMigration {
    private static final String CUTOVER_DDL = "db/maintenance/V305.20261220000000__cutover_user_email.sql";

    private UserEmailMigration() { }

    static boolean isEmpty(Connection connection) throws SQLException {
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()")) {
            r.next();
            return r.getLong(1) == 0;
        }
    }

    static boolean hasOldColumn(Connection connection) throws SQLException {
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = 'users' AND column_name = 'email'")) {
            r.next();
            return r.getLong(1) != 0;
        }
    }

    static boolean hasKeyMetadata(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() "
                + "AND table_name = 'user_email_key_metadata'")) {
            r.next();
            return r.getLong(1) != 0;
        }
    }

    static void verifyKey(Connection c, UserEmailKeySet keys, boolean allowInitialize) throws SQLException {
        String expected = keys.current("users.email.lookup-key-check:v1");
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT active_slot, migration_state, migration_epoch, active_key_id, lookup_key_check, "
                        + "pending_key_id, pending_key_check, " + UserEmailRotationState.ACTIVATED_OPERATION
                        + " FROM user_email_key_metadata m WHERE singleton_key = 1")) {
            if (r.next()) {
                var state = new UserEmailRotationState.Snapshot(r.getString(1), r.getString(2), r.getLong(3),
                        r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getBoolean(8));
                if ((!state.activatedOperation() && !"SINGLE".equals(state.state()))
                        || ((state.activatedOperation() || "B".equals(state.activeSlot())) && hasOldColumn(c))) {
                    throw new IllegalStateException("未対応のメール照合鍵移行状態です");
                }
                UserEmailRotationState.requireStartup(state, keys);
                if (state.activatedOperation()) {
                    UserEmailRotationSchemaCheck.requireActivatedSlots(c, state.slot(), "DUAL".equals(state.state()));
                } else if ("B".equals(state.activeSlot())) {
                    UserEmailRotationSchemaCheck.requireSingleSlot(c, state.slot());
                }
                return;
            }
        }
        if (!allowInitialize) throw new IllegalStateException("メール照合鍵の移行情報がありません");
        try (PreparedStatement s = c.prepareStatement(
                "INSERT INTO user_email_key_metadata (singleton_key, lookup_key_check, active_key_id) VALUES (1, ?, ?)")) {
            s.setString(1, expected);
            s.setString(2, keys.currentId());
            s.executeUpdate();
        }
    }

    static void run(Connection c, EncryptionService encryption, UserEmailKeySet keys,
            boolean backfill, boolean cutover) throws SQLException {
        if (!hasOldColumn(c)) return;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT COLLATION_NAME FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = 'users' AND column_name = 'email'")) {
            if (!r.next() || !"utf8mb4_0900_ai_ci".equals(r.getString(1))) {
                throw new IllegalStateException("旧メール列の照合順序が想定と異なります");
            }
        }
        boolean originalAutoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try (PreparedStatement select = c.prepareStatement(
                "SELECT id, email, email_ciphertext, email_lookup, "
                + "WEIGHT_STRING(email COLLATE utf8mb4_0900_ai_ci) FROM users ORDER BY id");
             ResultSet rows = select.executeQuery();
             PreparedStatement update = c.prepareStatement(
                "UPDATE users SET email_ciphertext = ?, email_lookup = ? WHERE id = ?")) {
            Set<String> seen = new HashSet<>();
            while (rows.next()) {
                String email = rows.getString(2);
                byte[] weight = rows.getBytes(5);
                if (email == null || weight == null) throw new IllegalStateException("メール移行の入力が不正です");
                String key = keys.current("users.email:v1:" + Base64.getEncoder().encodeToString(weight));
                if (!seen.add(key)) throw new IllegalStateException("メール照合の重複を検出しました");
                String cipher = rows.getString(3);
                String storedKey = rows.getString(4);
                if (backfill) {
                    cipher = encryption.encrypt(email);
                    update.setString(1, cipher);
                    update.setString(2, key);
                    update.setLong(3, rows.getLong(1));
                    if (update.executeUpdate() != 1) throw new IllegalStateException("メール移行の更新件数が不正です");
                } else if (!key.equals(storedKey) || cipher == null || !email.equals(encryption.decrypt(cipher))) {
                    throw new IllegalStateException("メール移行の検算に失敗しました");
                }
            }
            c.commit();
        } catch (RuntimeException | SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(originalAutoCommit);
        }
        if (cutover) {
            // 制約と旧列撤去は暗号文と照合値の全件検算後に行う。
            try (Statement s = c.createStatement()) {
                s.execute(new ClassPathResource(CUTOVER_DDL).getContentAsString(StandardCharsets.UTF_8));
            } catch (IOException failure) {
                throw new IllegalStateException("メール保守切替のDDLを読み込めません", failure);
            }
        }
    }
}
