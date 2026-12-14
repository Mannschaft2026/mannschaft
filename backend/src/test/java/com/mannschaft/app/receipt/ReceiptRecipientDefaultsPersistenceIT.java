package com.mannschaft.app.receipt;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.receipt.dto.ManualIssueReceiptRequest;
import com.mannschaft.app.receipt.entity.ReceiptIssuerSettingsEntity;
import com.mannschaft.app.receipt.entity.ReceiptRecipientDefaultsEntity;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.receipt.service.ReceiptManualIssueTransaction;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/** 手動発行の永続化、再送および暗号化を実 MySQL で検査する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ReceiptRecipientDefaultsPersistenceIT extends AbstractMySqlIntegrationTest {
    private static final long SCOPE = 921003551L;
    private static final long RECIPIENT = 921003552L;
    @Autowired ReceiptIssuerSettingsRepository settings;
    @Autowired ReceiptManualIssueTransaction transaction;
    @Autowired ReceiptRecipientDefaultsRepository defaults;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach void setUp() {
        settings.saveAndFlush(ReceiptIssuerSettingsEntity.builder().scopeType(ReceiptScopeType.TEAM)
                .scopeId(SCOPE).issuerName("発行者").build());
    }

    @AfterEach void cleanUp() {
        jdbc.update("DELETE FROM receipt_manual_requests WHERE scope_type='TEAM' AND scope_id=?", SCOPE);
        jdbc.update("DELETE FROM receipt_recipient_defaults WHERE scope_type='TEAM' AND scope_id=?", SCOPE);
        jdbc.update("DELETE FROM receipts WHERE scope_type='TEAM' AND scope_id=?", SCOPE);
        jdbc.update("DELETE FROM receipt_issuer_settings WHERE scope_type='TEAM' AND scope_id=?", SCOPE);
    }

    @Test void 同じ操作は一件で別操作は発行され暗号化した候補が更新される() {
        var id = UUID.randomUUID();
        var first = new ManualIssueReceiptRequest(id, RECIPIENT, "宛名一", "1234567", "住所一", "会費", BigDecimal.TEN);
        var receipt = transaction.issue(ReceiptScopeType.TEAM, SCOPE, 921003553L, first, "宛名一", "hash1");
        var retry = transaction.issue(ReceiptScopeType.TEAM, SCOPE, 921003553L, first, "宛名一", "hash1");
        assertThat(retry.getId()).isEqualTo(receipt.getId());
        assertThat(receipt.getPaymentDate()).isEqualTo(receipt.getIssuedAt().toLocalDate());
        assertThatThrownBy(() -> transaction.issue(ReceiptScopeType.TEAM, SCOPE, 921003553L, first, "宛名一", "other"))
                .isInstanceOf(BusinessException.class);
        var second = new ManualIssueReceiptRequest(UUID.randomUUID(), RECIPIENT, "宛名二", "", "", "会費", BigDecimal.TEN);
        var another = transaction.issue(ReceiptScopeType.TEAM, SCOPE, 921003554L, second, "宛名二", "hash2");
        assertThat(another.getId()).isNotEqualTo(receipt.getId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipts WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isEqualTo(2);
        var raw = jdbc.queryForMap("SELECT recipient_name, recipient_postal_code, recipient_address FROM receipt_recipient_defaults WHERE scope_type='TEAM' AND scope_id=? AND recipient_user_id=?", SCOPE, RECIPIENT);
        assertThat(raw.get("recipient_name")).isNotEqualTo("宛名二");
        assertThat(raw.get("recipient_postal_code")).isNotEqualTo("");
        assertThat(raw.get("recipient_address")).isNotEqualTo("");
        assertThat(receipt.getRecipientName()).isEqualTo("宛名一");
        var stored = defaults.findByScopeTypeAndScopeIdAndRecipientUserId(ReceiptScopeType.TEAM, SCOPE, RECIPIENT).orElseThrow();
        assertThat(stored.getRecipientName()).isEqualTo("宛名二");
        assertThat(stored.getRecipientPostalCode()).isEmpty();
        assertThat(stored.getRecipientAddress()).isEmpty();
        assertThat(defaults.findByScopeTypeAndScopeIdAndRecipientUserId(ReceiptScopeType.ORGANIZATION, SCOPE, RECIPIENT)).isEmpty();
        assertThat(defaults.findByScopeTypeAndScopeIdAndRecipientUserId(ReceiptScopeType.TEAM, SCOPE, RECIPIENT + 1)).isEmpty();
    }
    @Test void 同一要求と別要求の同時発行は採番を直列化する() throws Exception {
        var same = new ManualIssueReceiptRequest(UUID.randomUUID(), RECIPIENT, "宛名", "", "", "会費", BigDecimal.TEN);
        var other = new ManualIssueReceiptRequest(UUID.randomUUID(), RECIPIENT, "別名", "", "", "会費", BigDecimal.TEN);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var one = pool.submit(() -> { gate.await(); return transaction.issue(ReceiptScopeType.TEAM, SCOPE, 1L, same, "宛名", "same"); });
            var retry = pool.submit(() -> { gate.await(); return transaction.issue(ReceiptScopeType.TEAM, SCOPE, 2L, same, "宛名", "same"); });
            var another = pool.submit(() -> { gate.await(); return transaction.issue(ReceiptScopeType.TEAM, SCOPE, 3L, other, "別名", "other"); });
            gate.countDown();
            var a = one.get(30, TimeUnit.SECONDS);
            var b = retry.get(30, TimeUnit.SECONDS);
            var c = another.get(30, TimeUnit.SECONDS);
            assertThat(a.getId()).isEqualTo(b.getId()).isNotEqualTo(c.getId());
            assertThat(a.getReceiptNumber()).isNotEqualTo(c.getReceiptNumber());
            String lastName = a.getReceiptNumber().compareTo(c.getReceiptNumber()) > 0 ? "宛名" : "別名";
            assertThat(defaults.findByScopeTypeAndScopeIdAndRecipientUserId(ReceiptScopeType.TEAM, SCOPE, RECIPIENT)
                    .orElseThrow().getRecipientName()).isEqualTo(lastName);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipts WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipt_manual_requests WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipt_recipient_defaults WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isEqualTo(1);
    }

    @Test void 発行失敗では番号と候補と再送記録をロールバックする() {
        var request = new ManualIssueReceiptRequest(UUID.randomUUID(), RECIPIENT, "宛名", "", "", "会費", BigDecimal.TEN);
        jdbc.execute("CREATE TRIGGER cmp1003_reject_request BEFORE INSERT ON receipt_manual_requests FOR EACH ROW BEGIN IF NEW.scope_id = 921003551 AND NEW.scope_type = 'TEAM' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test failure'; END IF; END");
        try {
            assertThatThrownBy(() -> transaction.issue(ReceiptScopeType.TEAM, SCOPE, 1L, request, "宛名", "hash"))
                    .isInstanceOf(RuntimeException.class);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS cmp1003_reject_request");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipts WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipt_manual_requests WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM receipt_recipient_defaults WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isZero();
        assertThat(jdbc.queryForObject("SELECT next_receipt_number FROM receipt_issuer_settings WHERE scope_type='TEAM' AND scope_id=?", Integer.class, SCOPE)).isEqualTo(1);
    }

}
