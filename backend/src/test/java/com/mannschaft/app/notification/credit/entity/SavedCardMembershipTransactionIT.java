package com.mannschaft.app.notification.credit.entity;

import com.mannschaft.app.auth.event.UserAnonymizedEvent;
import com.mannschaft.app.auth.event.WithdrawalCancelledEvent;
import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.notification.credit.batch.SavedCardDetachBatch;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRegistrationRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.notification.credit.service.SavedCardDetachGateway;
import com.mannschaft.app.notification.credit.service.SavedCardDetachTransactions;
import com.mannschaft.app.payment.stripe.StripeNotificationCreditPaymentIntents;
import java.time.Clock;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.context.jdbc.SqlConfig;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
// 共通の test プロファイルは Flyway が無効で、JPA Entity を持たない組織 Customer 表は作られない。
@Sql(scripts = "classpath:db/migration/V296.20261215010000__create_notification_credit_customers.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@Sql(statements = "DROP TABLE IF EXISTS notification_credit_customers",
        executionPhase = Sql.ExecutionPhase.AFTER_TEST_CLASS)
@SqlConfig(transactionMode = SqlConfig.TransactionMode.ISOLATED)
class SavedCardMembershipTransactionIT extends AbstractMySqlIntegrationTest {
    @Autowired private SavedCardRepository cards;
    @Autowired private SavedCardRegistrationRepository registrations;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private TransactionTemplate tx;
    @Autowired private SavedCardDetachTransactions detach;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void 除名と同じトランザクションで停止しロールバックも連動する() {
        var ids = tx.execute(status -> {
            var managed = cards.save(SavedCardEntity.managedBy(3001L, 3002L, "pm_tx_managed", 3003L));
            var organization = cards.save(SavedCardEntity.organization(3001L, 3002L, "pm_tx_organization"));
            organization.confirm(SavedCardLifecycle.Evidence.CONTRACT, true, 3002L, Instant.parse("2026-12-15T01:00:00Z"), "v1");
            cards.flush();
            return java.util.List.of(managed.getId(), organization.getId());
        });
        try {
            tx.executeWithoutResult(status -> {
                events.publishEvent(new MembershipChangedEvent(3003L, "ORGANIZATION", 3001L, MembershipChangedEvent.ChangeType.REMOVED));
                status.setRollbackOnly();
            });
            var active = cards.findById(ids.get(0)).orElseThrow();
            assertThat(active.isUsable()).isTrue();
            assertThat(active.getNextDetachAt()).isNull();
            tx.executeWithoutResult(status -> events.publishEvent(new MembershipChangedEvent(3003L, "ORGANIZATION", 3001L, MembershipChangedEvent.ChangeType.REMOVED)));
            var revoked = cards.findById(ids.get(0)).orElseThrow();
            assertThat(revoked.isUsable()).isFalse();
            assertThat(revoked.getNextDetachAt()).isNotNull();
            assertThat(cards.findById(ids.get(1)).orElseThrow().getNextDetachAt()).isNull();
            assertThat(cards.findById(ids.get(1)).orElseThrow().isUsable()).isTrue();
        } finally {
            tx.executeWithoutResult(status -> cards.deleteAllById(ids));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 退会受付と即時退会では他組織の名義人カードも停止し取消で復活しない(boolean immediate) {
        var now = Instant.parse("2026-12-15T01:00:00Z");
        var ids = tx.execute(status -> {
            var first = cards.save(SavedCardEntity.managedBy(3001L, 3003L, "pm_withdraw_first", 3003L));
            var other = cards.save(SavedCardEntity.managedBy(3011L, 3012L, "pm_withdraw_other", 3003L));
            var corporate = SavedCardEntity.organization(3001L, 3003L, "pm_withdraw_corporate");
            corporate.confirm(SavedCardLifecycle.Evidence.CONTRACT, true, 3002L, now, "v1");
            cards.saveAndFlush(corporate);
            return java.util.List.of(first.getId(), other.getId(), corporate.getId());
        });

        try {
            var withdrawal = immediate ? new UserAnonymizedEvent(3003L, "withdrawal@example.invalid")
                    : new WithdrawalRequestedEvent(3003L, "withdrawal@example.invalid");
            tx.executeWithoutResult(status -> {
                events.publishEvent(withdrawal);
                status.setRollbackOnly();
            });
            assertThat(cards.findById(ids.getFirst()).orElseThrow().isUsable()).isTrue();

            tx.executeWithoutResult(status -> events.publishEvent(withdrawal));
            if (!immediate) {
                tx.executeWithoutResult(status -> events.publishEvent(new WithdrawalCancelledEvent(3003L)));
            }
            for (var id : ids.subList(0, 2)) {
                var revoked = cards.findById(id).orElseThrow();
                assertThat(revoked.isUsable()).isFalse();
                assertThat(revoked.getNextDetachAt()).isNotNull();
            }
            var corporate = cards.findById(ids.getLast()).orElseThrow();
            assertThat(corporate.isUsable()).isTrue();
            assertThat(corporate.getNextDetachAt()).isNull();
        } finally {
            tx.executeWithoutResult(status -> cards.deleteAllById(ids));
        }
    }

    @Test
    void 中断した取り外しを再確保し古い処理からの完了通知は反映しない() {
        var now = Instant.parse("2026-12-15T02:00:00Z");
        var id = tx.execute(status -> {
            var card = SavedCardEntity.managedBy(3001L, 3002L, "pm_tx_detach_retry", 3003L);
            card.revoke(now);
            return cards.saveAndFlush(card).getId();
        });

        try {
            var first = CompletableFuture.supplyAsync(() -> detach.claim(id, now));
            var second = CompletableFuture.supplyAsync(() -> detach.claim(id, now));
            var claims = java.util.stream.Stream.of(first.join(), second.join()).flatMap(java.util.Optional::stream).toList();
            assertThat(claims).hasSize(1);
            var oldClaim = claims.getFirst();
            assertThat(cards.findById(id).orElseThrow().isUsable()).isFalse();
            assertThat(detach.claim(id, oldClaim.leaseUntil().minusSeconds(1))).isEmpty();

            var retryAt = oldClaim.leaseUntil().plusSeconds(1);
            var retry = detach.claim(id, retryAt).orElseThrow();
            detach.complete(oldClaim, retryAt);
            assertThat(cards.findById(id).orElseThrow().getDetachedAt()).isNull();

            detach.complete(retry, retryAt);
            var detached = cards.findById(id).orElseThrow();
            assertThat(detached.getDetachedAt()).isEqualTo(retryAt);
            assertThat(detached.isUsable()).isFalse();
            assertThat(detach.claim(id, retryAt.plus(Duration.ofHours(1)))).isEmpty();
        } finally {
            tx.executeWithoutResult(status -> cards.deleteById(id));
        }
    }

    @Test
    void 期限切れの登録中カードだけ利用停止して取り外しを予約する() {
        var now = Instant.parse("2026-12-15T02:00:00Z");
        var ids = tx.execute(status -> {
            var card = cards.save(SavedCardEntity.registering(3001L, 3002L, "pm_tx_expired",
                    SavedCardLifecycle.Ownership.MANAGER, "manager-test"));
            var registration = registrations.save(SavedCardRegistrationEntity.start(3001L, 3002L,
                    SavedCardLifecycle.Ownership.MANAGER, "manager-test", "cus_tx_expired", now));
            registration.reserveCard(card.getId());
            return java.util.List.of(card.getId(), registration.getId());
        });
        try {
            assertThat(registrations.findExpiredRegistrationCardIds(now, SavedCardLifecycle.State.REGISTERING,
                    org.springframework.data.domain.PageRequest.of(0, 20))).contains(ids.get(0));
            detach.revokeExpiredRegistration(ids.get(0), now);
            var revoked = cards.findById(ids.get(0)).orElseThrow();
            assertThat(revoked.isUsable()).isFalse();
            assertThat(revoked.getState()).isEqualTo(SavedCardLifecycle.State.REVOKED);
            assertThat(revoked.getRevocationReason()).isEqualTo(SavedCardLifecycle.RevocationReason.REGISTRATION_EXPIRED);
            assertThat(revoked.getNextDetachAt()).isEqualTo(now.plusSeconds(60));
            assertThat(registrations.findExpiredRegistrationCardIds(now, SavedCardLifecycle.State.REGISTERING,
                    org.springframework.data.domain.PageRequest.of(0, 20))).doesNotContain(ids.get(0));
        } finally {
            tx.executeWithoutResult(status -> {
                registrations.deleteById(ids.get(1));
                cards.deleteById(ids.get(0));
            });
        }
    }

    @Test
    void Stripeの一時障害後は利用停止を維持して取り外しを再試行する() {
        var now = new AtomicReference<>(Instant.parse("2026-12-15T02:00:00Z"));
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> now.get());
        var gateway = mock(SavedCardDetachGateway.class);
        doThrow(new IllegalStateException("temporary test failure"))
                .doAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return null;
                })
                .when(gateway).detach(eq("pm_tx_batch_retry"), eq("cus_card_membership_retry"), anyString());
        var purchases = mock(NotificationCreditPurchaseRepository.class);
        var paymentIntents = mock(StripeNotificationCreditPaymentIntents.class);
        var batch = new SavedCardDetachBatch(cards, registrations, detach, gateway, purchases, paymentIntents, clock);
        var id = tx.execute(status -> {
            jdbc.update("""
                    INSERT INTO notification_credit_customers (id, organization_id, stripe_customer_id, idempotency_key)
                    VALUES (UUID_TO_BIN(UUID()), 3077, 'cus_card_membership_retry', 'card_membership_retry')
                    """);
            var card = SavedCardEntity.managedBy(3077L, 3002L, "pm_tx_batch_retry", 3003L);
            card.revoke(now.get());
            return cards.saveAndFlush(card).getId();
        });

        try {
            when(purchases.findPendingPaymentIntentIdsForSavedCard(id)).thenReturn(List.of("pi_tx_pending"));
            doThrow(new IllegalStateException("temporary cancellation failure")).doNothing()
                    .when(paymentIntents).cancelIfUnsettled("pi_tx_pending");

            batch.runBatch();
            var pending = cards.findById(id).orElseThrow();
            assertThat(pending.getDetachedAt()).isNull();
            assertThat(pending.isUsable()).isFalse();

            batch.runBatch();
            verifyNoInteractions(gateway);

            now.set(pending.getNextDetachAt());
            batch.runBatch();
            var retry = cards.findById(id).orElseThrow();
            assertThat(retry.getDetachedAt()).isNull();
            assertThat(retry.isUsable()).isFalse();
            var ordered = inOrder(paymentIntents, gateway);
            ordered.verify(paymentIntents, times(2)).cancelIfUnsettled("pi_tx_pending");
            ordered.verify(gateway).detach(eq("pm_tx_batch_retry"), eq("cus_card_membership_retry"), anyString());

            now.set(retry.getNextDetachAt());
            batch.runBatch();
            assertThat(cards.findById(id).orElseThrow().getDetachedAt()).isEqualTo(now.get());
            batch.runBatch();
            ordered.verify(paymentIntents).cancelIfUnsettled("pi_tx_pending");
            ordered.verify(gateway).detach(eq("pm_tx_batch_retry"), eq("cus_card_membership_retry"), anyString());
            ordered.verifyNoMoreInteractions();
        } finally {
            tx.executeWithoutResult(status -> {
                cards.deleteById(id);
                jdbc.update("DELETE FROM notification_credit_customers WHERE organization_id = 3077");
            });
        }
    }
}
