package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.recruitment.RecruitmentParticipationType;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import java.time.Duration;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 実 MySQL と Valkey で承認済みの同一試行のみを再取得する。 */
@Import(EscrowApprovalAttemptIT.RedisConfiguration.class)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EscrowApprovalAttemptIT extends AbstractMySqlIntegrationTest {
    @TestConfiguration
    static class RedisConfiguration {
        @Bean(destroyMethod = "stop")
        GenericContainer<?> approvalValkey() {
            var container = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379);
            container.start();
            return container;
        }
        @Bean(destroyMethod = "destroy")
        LettuceConnectionFactory approvalConnection(GenericContainer<?> approvalValkey) {
            var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(
                    approvalValkey.getHost(), approvalValkey.getFirstMappedPort()));
            return factory;
        }
        @Bean @Primary
        PaymentApprovalStore realApprovalStore(LettuceConnectionFactory approvalConnection) {
            var template = new StringRedisTemplate(approvalConnection);
            template.afterPropertiesSet();
            return new PaymentApprovalStore(template, Duration.ofMinutes(5));
        }
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transaction;
    @Autowired private EscrowPaymentApprovalService service;
    @Autowired private PaymentApprovalStore store;
    @Autowired private EscrowTransactionRepository escrows;
    @Autowired private ConnectAccountRepository accounts;
    @Autowired private RecruitmentListingRepository listings;
    @MockitoBean private StripePaymentProvider stripe;

    @Test
    void 承認済み本人の同一セッションだけが既存PIを再取得できる() {
        var fixture = transaction.execute(status -> seed());
        var escrow = fixture.escrow();
        try {
            var prepared = service.prepare(escrow.getId(), 999L, "session-one");
            assertThat(prepared.payeeName()).isEqualTo("謝礼の受取人");
            assertThat(prepared.listingTitle()).isEqualTo("謝礼の募集");
            var binding = service.currentBinding(escrow.getId(), 999L, "session-one");
            assertThat(store.verify(prepared.transactionId().toString(), binding)).isTrue();
            when(stripe.retrievePaymentIntentClientSecret("pi_approval_test"))
                    .thenReturn(new StripePaymentProvider.PaymentIntentInfo("pi_approval_test", "secret_test", "requires_action"));
            assertThat(service.reserve(escrow.getId(), prepared.transactionId(), 999L, "session-one")).isEqualTo("secret_test");
            assertThat(service.reserve(escrow.getId(), prepared.transactionId(), 999L, "session-one")).isEqualTo("secret_test");
            assertThatThrownBy(() -> service.reserve(escrow.getId(), prepared.transactionId(), 999L, "session-two"))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.reserve(escrow.getId(), prepared.transactionId(), 998L, "session-one"))
                    .isInstanceOf(BusinessException.class);
            escrow.setAmount(1026L);
            escrows.saveAndFlush(escrow);
            assertThatThrownBy(() -> service.reserve(escrow.getId(), prepared.transactionId(), 999L, "session-one"))
                    .isInstanceOf(BusinessException.class);
            verify(stripe, times(2)).retrievePaymentIntentClientSecret("pi_approval_test");
        } finally {
            transaction.executeWithoutResult(status -> {
                String escrowId = escrow.getId().toString();
                jdbc.update("DELETE FROM escrow_approval_attempts WHERE escrow_id = UUID_TO_BIN(?)", escrowId);
                jdbc.update("DELETE FROM escrow_transactions WHERE id = UUID_TO_BIN(?)", escrowId);
                jdbc.update("DELETE FROM connect_accounts WHERE id = UUID_TO_BIN(?)", escrow.getPayeeConnectAccountId().toString());
                jdbc.update("DELETE FROM recruitment_listings WHERE id = ?", escrow.getSourceId());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.payeeId());
            });
        }
    }

    private Fixture seed() {
        LocalDateTime now = LocalDateTime.now();
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, "escrow-payee@example.com");
        jdbc.update("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) VALUES (?, ?, 'A', 'B', '謝礼の受取人', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup());
        Long payeeUserId = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
        var listing = listings.saveAndFlush(RecruitmentListingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(10L).categoryId(1L).title("謝礼の募集")
                .participationType(RecruitmentParticipationType.INDIVIDUAL).startAt(now.plusDays(3))
                .endAt(now.plusDays(4)).applicationDeadline(now.plusDays(1)).autoCancelAt(now.plusDays(2))
                .capacity(10).minCapacity(1).createdBy(999L).build());
        var payee = accounts.saveAndFlush(ConnectAccountEntity.builder().scopeKind(ScopeKind.USER).scopeId(payeeUserId)
                .stripeAccountId("acct_approval_test").payoutsEnabled(true).build());
        var escrow = escrows.saveAndFlush(EscrowTransactionEntity.builder()
                .sourceKind(EscrowSourceKind.RECRUITMENT).sourceId(listing.getId()).sourceParticipantId(20L)
                .captureMode(EscrowCaptureMode.MANUAL).payerScopeKind(ScopeKind.USER).payerScopeId(999L)
                .payerStripeCustomerId("cus_approval_test").payeeKind(ScopeKind.USER).payeeConnectAccountId(payee.getId())
                .faceAmount(1000L).amount(1025L).currency("JPY").applicationFeeAmount(50L).feePolicyKey("DEFAULT")
                .status(EscrowStatus.PENDING_CONFIRMATION).stripePaymentIntentId("pi_approval_test").build());
        return new Fixture(escrow, payeeUserId);
    }

    private record Fixture(EscrowTransactionEntity escrow, Long payeeId) { }
}
