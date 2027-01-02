package com.mannschaft.app.tournament.fee;

import com.mannschaft.app.auth.UserConstants;
import com.mannschaft.app.common.token.SecretTokenVault;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 大会費決済の再実行権を消去し、署名済み Stripe 通知の照合に必要な参照を維持する。 */
@Service
@RequiredArgsConstructor
public class TournamentTeamFeeWithdrawalPrivacyService {
    private static final String HASH_PREFIX = "purged:";
    private static final SecretTokenVault VAULT = new SecretTokenVault();

    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void clearForWithdrawal(long userId) {
        if (userId == UserConstants.SENTINEL_USER_ID) {
            throw new IllegalArgumentException("退会者のIDを指定してください");
        }
        var rows = jdbc.query("""
                SELECT approval_id, stripe_customer_id
                FROM tournament_team_fee_approval_attempts
                WHERE payer_user_id = ?
                ORDER BY approval_id FOR UPDATE
                """, (rs, row) -> new Object[]{UserConstants.SENTINEL_USER_ID,
                customerFingerprint(rs.getString("stripe_customer_id")), rs.getString("approval_id")}, userId);
        if (!rows.isEmpty()) {
            // 未送信の予約は既存の期限切れ処理に任せる。送信済みの義務枠や決済・セッション参照は維持する。
            jdbc.batchUpdate("""
                    UPDATE tournament_team_fee_approval_attempts
                    SET payer_user_id = ?, session_hash = '', client_key_hash = '',
                        binding_json = 'null', stripe_customer_id = ?
                    WHERE approval_id = ?
                    """, rows);
        }
    }

    private static String customerFingerprint(String customer) {
        return customer == null ? null : HASH_PREFIX + VAULT.hash(customer);
    }

    static boolean matchesCustomer(String stored, String customer) {
        if (stored == null || !stored.startsWith(HASH_PREFIX)) {
            return Objects.equals(stored, customer);
        }
        return customer != null && VAULT.matches(customer, stored.substring(HASH_PREFIX.length()));
    }
}
