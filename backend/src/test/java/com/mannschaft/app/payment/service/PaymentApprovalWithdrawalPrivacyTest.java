package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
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

class PaymentApprovalWithdrawalPrivacyTest {
    @Test
    void 退会後は再実行を拒み送信済み会費の記帳と別人の義務枠を維持する() {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc = new JdbcTemplate(db);
            createTables(jdbc);
            UUID sending = UUID.randomUUID();
            UUID reserved = UUID.randomUUID();
            UUID sibling = UUID.randomUUID();
            UUID other = UUID.randomUUID();
            attempt(jdbc, sending, 7, 8, "8:5", "SENDING", null);
            attempt(jdbc, reserved, 8, 7, "7:5", "RESERVED", null);
            attempt(jdbc, sibling, 8, 9, "9:5", "SENDING", 105L);
            attempt(jdbc, other, 8, 9, "9:6", "SENDING", 106L);
            jdbc.update("INSERT INTO member_payment_batch_approval_attempts VALUES ('affected',8), ('other',8), ('payer',7)");
            jdbc.update("INSERT INTO member_payment_batch_approval_lines VALUES (?, 'affected', 7), (?, 'affected',9), (?, 'other',9), (?, 'payer',8)",
                    reserved.toString(), sibling.toString(), other.toString(), UUID.randomUUID().toString());
            jdbc.update("INSERT INTO membership_card_setups VALUES (1,7,NULL), (2,7,41), (3,8,42)");
            jdbc.update("INSERT INTO member_payments VALUES (105,3000), (106,5000), (107,7000)");

            var manager = new DataSourceTransactionManager(db);
            var privacy = new PaymentApprovalWithdrawalPrivacyService(jdbc);
            var tx = new TransactionTemplate(manager);
            tx.executeWithoutResult(status -> privacy.clearForWithdrawal(7L));
            tx.executeWithoutResult(status -> privacy.clearForWithdrawal(7L));

            assertThat(jdbc.queryForList("SELECT approval_id FROM member_payment_batch_approval_attempts", String.class))
                    .containsExactly("other");
            assertThat(jdbc.queryForList("SELECT approval_id FROM member_payment_batch_approval_lines", String.class))
                    .containsExactly("other");
            assertThat(jdbc.queryForList("SELECT id FROM membership_card_setups", Long.class)).containsExactly(3L);
            assertThat(jdbc.queryForList("SELECT amount FROM member_payments ORDER BY id", Long.class))
                    .containsExactly(3000L, 5000L, 7000L);

            var attempts = new MemberPaymentApprovalAttemptService(jdbc, mock(MemberPaymentRepository.class),
                    new ObjectMapper(), manager, mock(UserOperationGuard.class));
            var erased = attempts.find(sending);
            assertThat(erased.payerId()).isZero();
            assertThat(erased.sessionHash()).isEmpty();
            assertThat(erased.clientKeyHash()).isEmpty();
            assertThat(erased.binding()).isNull();
            assertThat(erased.snapshot()).isNull();
            assertThatThrownBy(() -> attempts.requireSame(erased, sending, 5L, 8L,
                    new PaymentApprovalActor(7L, "session"), "key", null))
                    .isInstanceOfSatisfying(BusinessException.class, ex ->
                            assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
            assertThatThrownBy(() -> attempts.startSending(sending, attempt -> {
                throw new AssertionError("退会後に送信を開始しました");
            })).isInstanceOfSatisfying(BusinessException.class, ex ->
                    assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
            assertThat(attempts.find(reserved).beneficiaryId()).isZero();
            assertThat(attempts.find(reserved).state()).isEqualTo("ABANDONED");
            assertThat(attempts.find(sibling).binding()).isNull();
            assertThat(attempts.find(sibling).memberPaymentId()).isEqualTo(105L);
            assertThat(attempts.find(other).sessionHash()).isEqualTo("session");
            assertThat(jdbc.queryForList("SELECT active_obligation FROM member_payment_approval_attempts "
                            + "WHERE active_obligation IS NOT NULL ORDER BY active_obligation", String.class))
                    .containsExactly("8:5", "9:5", "9:6");

            attempts.recordPayment(sending, 107L);
            assertThat(attempts.find(sending).memberPaymentId()).isEqualTo(107L);
        } finally {
            db.shutdown();
        }
    }

    private static void attempt(JdbcTemplate jdbc, UUID id, long payer, long beneficiary,
                                String obligation, String state, Long payment) {
        jdbc.update("""
                INSERT INTO member_payment_approval_attempts VALUES (
                    ?, ?, ?, 5, ?, 'session', 'key_hash',
                    '{"user":"7","session":"session","operation":"DUE","scope":"TEAM:1","purchaseKey":"5",
                      "amount":3000,"currency":"JPY","contents":"個人情報","paymentMethod":"pm_fixture"}',
                    '{"paymentMethodId":"pm_fixture"}',
                    ?, ?, CURRENT_TIMESTAMP
                )
                """, id.toString(), payer, beneficiary, obligation, payment, state);
    }

    private static void createTables(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE member_payment_approval_attempts (
                    approval_id VARCHAR(36) PRIMARY KEY, payer_user_id BIGINT NOT NULL, beneficiary_user_id BIGINT NOT NULL,
                    payment_item_id BIGINT NOT NULL, active_obligation VARCHAR(64), session_hash VARCHAR(128) NOT NULL,
                    client_key_hash VARCHAR(128) NOT NULL, binding_json VARCHAR(1000) NOT NULL, snapshot_json VARCHAR(1000) NOT NULL,
                    member_payment_id BIGINT, attempt_state VARCHAR(16), sending_started_at TIMESTAMP
                )
                """);
        jdbc.execute("CREATE TABLE member_payment_batch_approval_attempts (approval_id VARCHAR(36) PRIMARY KEY, payer_user_id BIGINT)");
        jdbc.execute("""
                CREATE TABLE member_payment_batch_approval_lines (
                    line_id VARCHAR(36) PRIMARY KEY, approval_id VARCHAR(36), beneficiary_user_id BIGINT,
                    FOREIGN KEY (approval_id) REFERENCES member_payment_batch_approval_attempts (approval_id)
                )
                """);
        jdbc.execute("CREATE TABLE membership_card_setups (id BIGINT PRIMARY KEY, user_id BIGINT, customer_record_id BIGINT)");
        jdbc.execute("CREATE TABLE member_payments (id BIGINT PRIMARY KEY, amount BIGINT)");
    }
}
