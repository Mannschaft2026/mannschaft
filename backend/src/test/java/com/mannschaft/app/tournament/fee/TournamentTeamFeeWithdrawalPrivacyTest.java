package com.mannschaft.app.tournament.fee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.service.TeamHostedPaymentFacade;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TournamentTeamFeeWithdrawalPrivacyTest {
    @Test
    void 退会後も同じStripe完了通知を受け入れ本人の再実行権と顧客IDを消去する() {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("""
                    CREATE TABLE tournament_team_fee_approval_attempts (
                        approval_id VARCHAR(36) PRIMARY KEY, payer_user_id BIGINT, active_obligation VARCHAR(80),
                        team_id BIGINT, payment_item_id BIGINT, session_hash VARCHAR(128), client_key_hash VARCHAR(128),
                        binding_json VARCHAR(1000), member_payment_id BIGINT, stripe_customer_id VARCHAR(100),
                        stripe_session_id VARCHAR(100), attempt_state VARCHAR(16), sending_started_at TIMESTAMP
                    )
                    """);
            UUID approval = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO tournament_team_fee_approval_attempts VALUES
                        (?, 7, '41:fee', 41, 48, 'session', 'key_hash', '{"user":"7"}', 63,
                            'cus_example', 'cs_example', 'SENDING', CURRENT_TIMESTAMP),
                        (?, 8, '42:fee', 42, 48, 'session', 'key_hash', '{"user":"8"}', 64,
                            'cus_other', 'cs_other', 'SENDING', CURRENT_TIMESTAMP)
                    """, approval.toString(), UUID.randomUUID().toString());
            var repository = mock(TournamentTeamFeeAttemptRepository.class);
            when(repository.findByMemberPaymentId(63L)).thenAnswer(invocation -> Optional.of(
                    jdbc.queryForObject("SELECT * FROM tournament_team_fee_approval_attempts WHERE member_payment_id = 63",
                            (rs, row) -> {
                                var attempt = mock(TournamentTeamFeeAttemptEntity.class);
                                when(attempt.getApprovalId()).thenReturn(UUID.fromString(rs.getString("approval_id")));
                                when(attempt.getStripeCustomerId()).thenReturn(rs.getString("stripe_customer_id"));
                                when(attempt.getStripeSessionId()).thenReturn(rs.getString("stripe_session_id"));
                                return attempt;
                            })));
            var verifier = new TournamentTeamFeeWebhookVerifier(repository);
            assertThat(matches(verifier, approval, "cus_example")).isTrue();
            var manager = new DataSourceTransactionManager(db);
            var privacy = new TournamentTeamFeeWithdrawalPrivacyService(jdbc);
            var transaction = new TransactionTemplate(manager);
            transaction.executeWithoutResult(status -> privacy.clearForWithdrawal(7L));
            transaction.executeWithoutResult(status -> privacy.clearForWithdrawal(7L));

            var payments = mock(TeamHostedPaymentFacade.class);
            var attempts = new TournamentTeamFeeAttemptService(jdbc, payments, new ObjectMapper(),
                    manager, mock(UserOperationGuard.class));
            var erased = attempts.find(approval);
            assertThat(erased.payer()).isZero();
            assertThat(erased.session()).isEmpty();
            assertThat(erased.keyHash()).isEmpty();
            assertThat(erased.binding()).isNull();
            assertThat(erased.customerId()).startsWith("purged:").doesNotContain("cus_example");
            assertThat(erased.paymentId()).isEqualTo(63L);
            assertThat(erased.stripeSessionId()).isEqualTo("cs_example");
            assertThat(erased.state()).isEqualTo("SENDING");
            assertThat(jdbc.queryForObject("SELECT active_obligation FROM tournament_team_fee_approval_attempts WHERE member_payment_id = 63",
                    String.class)).isEqualTo("41:fee");
            assertThatThrownBy(() -> attempts.requireOwner(erased, new PaymentApprovalActor(7L, "session"),
                    "key", UUID.randomUUID(), 41L))
                    .isInstanceOfSatisfying(BusinessException.class, ex ->
                            assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
            assertThatThrownBy(() -> attempts.start(approval, attempt -> {
                throw new AssertionError("退会後に送信を開始しました");
            })).isInstanceOfSatisfying(BusinessException.class, ex ->
                    assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
            assertThat(matches(verifier, approval, "cus_example")).isTrue();
            assertThat(matches(verifier, approval, "cus_other")).isFalse();
            assertThat(jdbc.queryForObject("SELECT stripe_customer_id FROM tournament_team_fee_approval_attempts WHERE member_payment_id = 64",
                    String.class)).isEqualTo("cus_other");
        } finally {
            db.shutdown();
        }
    }

    private static boolean matches(TournamentTeamFeeWebhookVerifier verifier, UUID approval, String customer) {
        return verifier.matches(63L, BigDecimal.valueOf(3000), "cs_example", customer,
                "JPY", 3000L, "team-fee-" + approval);
    }
}
