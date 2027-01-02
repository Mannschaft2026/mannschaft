package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationEntity;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationStatus;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MembershipPayerWithdrawalCancellationRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import com.mannschaft.app.payment.service.MembershipUserCancelService;
import com.mannschaft.app.payment.service.StripeWebhookService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261203-2043（P2）: 会費契約の期末解約（利用者の解約）を「意図の記録（tx1）→ Stripe → 確定（tx2）」にし、
 * Stripe と DB の期末解約予約のずれを {@code customer.subscription.updated} と日次整合で収束させ、由来の分からない
 * ずれは警報することを<b>実 MySQL・実 Spring プロキシ</b>で検証する（AC1〜AC10）。Stripe だけをモックする。
 *
 * <p>クラスに {@code @Transactional} を付けない。tx1・tx2 は {@code REQUIRES_NEW} の別トランザクションで、
 * その境界と行ロック（{@code SELECT ... FOR UPDATE}）こそが検証対象だからである（金型: {@link MembershipEligibilityLossIT}）。
 * 準備データは {@link TransactionTemplate} で確定し、名前を一意にして {@code @AfterEach} で片付ける。</p>
 *
 * <p>tx2 の失敗は、モックではなく DB のトリガー（対象の Stripe ID の行で {@code cancel_at_period_end} を立てる UPDATE だけを
 * {@code SIGNAL} で失敗させる）で再現する。Spring の構成キーを増やさないため、override は
 * {@link MembershipSubscriptionBeneficiaryOpsContractIT} と同じ {@code @MockitoBean(types = StripePaymentProvider)} だけにする。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("CMP-261203-2043 会費契約の期末解約の意図先行とずれの収束・警報（実 MySQL）")
class MembershipUserCancelIntentIT extends AbstractMySqlIntegrationTest {

    /** Stripe が返す期末（2027-02-01T00:00:00Z 相当の unix 秒）。 */
    private static final long PERIOD_END_EPOCH = 1_801_440_000L;
    /** Stripe が返す期首（2027-01-01T00:00:00Z 相当の unix 秒）。 */
    private static final long PERIOD_START_EPOCH = 1_798_761_600L;
    /**
     * 期末 epoch を実装と同じ規約（{@link UserZoneLocalDateTimeParser#SERVER_ZONE}＝Asia/Tokyo）で日付化した期待値。
     * 実行環境の既定タイムゾーンに依存させないため、日付を直書きせず同じ変換で求める。
     */
    private static final LocalDate PERIOD_END = Instant.ofEpochSecond(PERIOD_END_EPOCH)
            .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDate();
    private static final String FAIL_TRIGGER = "trg_cmp2043_fail_cancel_flag";
    private static final String DRIFT_METRIC = "membership.subscription.stripe_drift";
    private static final String NOT_FOUND = "MEMBERSHIP_BILLING_015";
    /** 利用者の期末解約を処理中（意図が残っている）のためスキップ・再開できない（409）。 */
    private static final String CANCEL_IN_PROGRESS = "MEMBERSHIP_BILLING_027";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MembershipUserCancelService membershipUserCancelService;
    @Autowired private StripeWebhookService stripeWebhookService;
    @Autowired private MembershipEligibilityLossService eligibilityLossService;
    @Autowired private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Autowired private MembershipPayerWithdrawalCancellationRepository cancellationRepository;
    @Autowired private StripeWebhookEventRepository webhookEventRepository;
    @Autowired private StripePaymentProvider stripePaymentProvider;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private com.mannschaft.app.payment.service.MembershipPayerWithdrawalTxService payerWithdrawalTxService;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private com.mannschaft.app.payment.connect.ConnectAccountRepository accountRepositoryForTest;
    private final List<UUID> createdAccounts = new ArrayList<>();
    @Autowired private com.mannschaft.app.payment.service.MembershipApprovalAttemptStore approvalAttempts;
    @Autowired private com.mannschaft.app.payment.service.PaymentItemAccessFacade paymentItemAccessFacade;
    @PersistenceContext private EntityManager em;

    private final List<UUID> createdContracts = new ArrayList<>();
    private final List<Long> createdUsers = new ArrayList<>();
    private final List<Long> createdTeams = new ArrayList<>();
    private final List<Long> createdItems = new ArrayList<>();
    private final List<String> createdEvents = new ArrayList<>();

    private Long teamId;
    private Long otherTeamId;
    /** 払い手の保護者。 */
    private Long parent;
    /** 受益者の子（チーム会員）。 */
    private Long child;
    private Long itemId;

    @BeforeEach
    void setUp() {
        Mockito.reset(stripePaymentProvider);
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(anyString(), anyString()))
                .thenAnswer(inv -> new StripePaymentProvider.SubscriptionInfo(
                        inv.getArgument(0), "active", PERIOD_END_EPOCH));
        stubStripeDetail(true);
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("UCI チーム");
            otherTeamId = insertTeam("UCI 他チーム");
            parent = insertUser("uci-parent@example.com");
            child = insertUser("uci-child@example.com");
            MembershipTestHelper.insertMembership(em, child, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            insertGuardianLink(parent, child);
            itemId = insertRecurringItem("UCI 月会費", teamId);
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        dropFailTrigger();
        List<UUID> notDeleted = new ArrayList<>();
        transactionTemplate.executeWithoutResult(tx -> {
            for (String eventId : createdEvents) {
                em.createNativeQuery("DELETE FROM stripe_webhook_events WHERE event_id = :id")
                        .setParameter("id", eventId).executeUpdate();
            }
            for (UUID id : createdContracts) {
                // BINARY(16) の列へは UUID を 16 進文字列にして UNHEX で渡す（ドライバの UUID 束縛に依存しない）。
                String hex = id.toString().replace("-", "");
                em.createNativeQuery("DELETE FROM membership_payer_withdrawal_cancellations "
                                + "WHERE subscription_id = UNHEX(:hex)")
                        .setParameter("hex", hex).executeUpdate();
                int deleted = em.createNativeQuery("DELETE FROM membership_subscriptions WHERE id = UNHEX(:hex)")
                        .setParameter("hex", hex).executeUpdate();
                if (deleted != 1) {
                    notDeleted.add(id);
                }
            }
            for (UUID id : createdAccounts) accountRepositoryForTest.deleteById(id);
            for (Long id : createdItems) {
                em.createNativeQuery("DELETE FROM payment_items WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
            for (Long id : createdUsers) {
                em.createNativeQuery("DELETE FROM parental_consent_links WHERE child_user_id = :id "
                                + "OR parent_user_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", id)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", id)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : createdTeams) {
                em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", id).executeUpdate();
            }
        });
        // 片付けの成否はトランザクションの外で確かめる（中で落とすと片付け全体が巻き戻る）。
        assertThat(notDeleted).as("後片付けで消せなかった契約").isEmpty();
    }

    @Test
    @DisplayName("再開の結果が不明でも解約を受領し、Stripe/Webhook 後の再開照合で解約を上書きしない")
    void 再開結果不明でも解約を優先する() throws Exception {
        String stripeId = "sub_cancel_priority_" + System.nanoTime();
        UUID subId = newContract(child, parent, stripeId);
        var sub = find(subId);
        UUID attemptId = UUID.randomUUID();
        UUID approvalId = UUID.randomUUID();
        var attempt = new com.mannschaft.app.payment.service.MembershipApprovalAttemptStore.Attempt(
                attemptId, approvalId, "RESUME", itemId, child, parent, "a".repeat(64),
                "snapshot", "PREPARED", null, null);
        approvalAttempts.prepare(attempt);
        assertThat(approvalAttempts.advance(attemptId, "PREPARED", "RESERVED", null, null)).isTrue();
        approvalAttempts.advance(attemptId, "RESERVED", "CONSUMING", null, null);
        approvalAttempts.advance(attemptId, "CONSUMING", "AUTHORIZED", null, null);
        approvalAttempts.advance(attemptId, "AUTHORIZED", "STARTED", null, null);
        var expected = new com.mannschaft.app.payment.service.MembershipSubscriptionService.ResumeTerms(
                subId, itemId, child, parent, ScopeKind.TEAM, teamId, sub.getPayeeConnectAccountId(),
                "original", null, null);
        try {
            createFailTrigger(stripeId);
            MockHttpServletResponse failed = cancel(parent, subId);
            assertThat(failed.getStatus()).as(failed.getContentAsString()).isEqualTo(500);
            assertThat(find(subId).getUserCancelIntentId()).isNotNull();
            verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq(stripeId), anyString());
            assertThatThrownBy(() -> paymentItemAccessFacade.resumeApproved(subId, parent, expected, "resume-priority-test"))
                    .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
            dropFailTrigger();
            deliver("customer.subscription.updated", stripeId);
            assertThat(find(subId).getCancelAtPeriodEnd()).isTrue();
            assertThatThrownBy(() -> paymentItemAccessFacade.resumeApproved(subId, parent, expected, "resume-priority-test"))
                    .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
            verify(stripePaymentProvider, never()).resumeSubscriptionCollection(anyString(), anyString());
            assertThat(find(subId).getCancelAtPeriodEnd()).isTrue();
        } finally {
            dropFailTrigger();
            jdbcTemplate.update("DELETE FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?)", attemptId.toString());
        }
    }

    @Test
    @DisplayName("Stripeの再開応答待ち中も解約を確定でき、遅い再開応答は解約を上書きしない")
    void 再開の外部応答待ちに解約が先に確定する() throws Exception {
        String stripeId = "sub_cancel_during_resume_" + System.nanoTime();
        var accountRepository = accountRepositoryForTest;
        var accountId = transactionTemplate.execute(tx -> accountRepository.saveAndFlush(
                com.mannschaft.app.payment.connect.ConnectAccountEntity.builder()
                        .scopeKind(ScopeKind.TEAM).scopeId(teamId).stripeAccountId("acct_cancel_" + System.nanoTime())
                        .onboardingStatus(com.mannschaft.app.payment.connect.OnboardingStatus.READY)
                        .chargesEnabled(true).payoutsEnabled(true).build()).getId());
        createdAccounts.add(accountId);
        var account = accountRepository.findById(accountId).orElseThrow();
        var skipUntil = LocalDate.of(2040, 2, 1);
        UUID subId = transactionTemplate.execute(tx -> {
            var sub = MembershipSubscriptionEntity.builder().paymentItemId(itemId).beneficiaryUserId(child).payerUserId(parent)
                    .scopeKind(ScopeKind.TEAM).scopeId(teamId).payeeConnectAccountId(accountId)
                    .stripeCustomerId("cus_cancel_priority").billingInterval(BillingInterval.MONTHLY)
                    .status(MembershipSubscriptionStatus.ACTIVE).feePolicyKey("DEFAULT").faceAmount(3000).currency("JPY")
                    .stripeSubscriptionId(stripeId).currentPeriodStart(LocalDate.of(2026, 12, 1))
                    .currentPeriodEnd(LocalDate.of(2026, 12, 31)).cancelAtPeriodEnd(false).skipUntil(skipUntil).build();
            sub.linkRecurringPrices("price_cancel_priority", null);
            return membershipSubscriptionRepository.saveAndFlush(sub).getId();
        });
        createdContracts.add(subId);
        String name = transactionTemplate.execute(tx -> (String) em.createNativeQuery(
                "SELECT name FROM payment_items WHERE id = :id").setParameter("id", itemId).getSingleResult());
        long resumesAt = skipUntil.atStartOfDay(UserZoneLocalDateTimeParser.SERVER_ZONE).toEpochSecond();
        var stripe = new StripePaymentProvider.MembershipResumeSnapshot(stripeId, "cus_cancel_priority", "active", false,
                "pm_cancel_priority", account.getStripeAccountId(), "void", resumesAt, 2200000000L, 3000L, "JPY",
                List.of(new StripePaymentProvider.MembershipRecurringItem("si_cancel_priority", "price_cancel_priority", 1, 3000, "JPY", "month", 1)));
        var expected = new com.mannschaft.app.payment.service.MembershipSubscriptionService.ResumeTerms(
                subId, itemId, child, parent, ScopeKind.TEAM, teamId, accountId, name, skipUntil, stripe);
        when(stripePaymentProvider.retrieveMembershipResumeSnapshot(stripeId)).thenReturn(stripe);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(inv -> {
            entered.countDown();
            if (!release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("resume timeout");
            return null;
        }).when(stripePaymentProvider).resumeSubscriptionCollection(eq(stripeId), anyString());
        CompletableFuture<?> resuming = CompletableFuture.runAsync(() -> paymentItemAccessFacade.resumeApproved(
                subId, parent, expected, "resume-priority-inflight"));
        try {
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<?> cancelling = CompletableFuture.runAsync(() -> membershipUserCancelService.cancel(subId, parent));
            cancelling.get(5, TimeUnit.SECONDS);
            deliver("customer.subscription.updated", stripeId);
            assertThat(find(subId).getCancelAtPeriodEnd()).isTrue();
            release.countDown();
            assertThatThrownBy(() -> resuming.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(com.mannschaft.app.common.BusinessException.class);
            assertThat(find(subId).getCancelAtPeriodEnd()).isTrue();
            assertThat(find(subId).getSkipUntil()).isEqualTo(skipUntil);
        } finally {
            release.countDown();
            try { resuming.get(30, TimeUnit.SECONDS); } catch (Exception ignored) { }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1: Stripe 成功・tx2 失敗 → 意図が残り 5xx。updated webhook / 日次整合が USER で確定し意図を消す
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: Stripe 成功後に tx2 が失敗したら 5xx で意図が残り、customer.subscription.updated が USER で確定して意図を消す")
    void AC1_tx2失敗の後updatedで収束する() throws Exception {
        String stripeId = "sub_uci_ac1w_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        createFailTrigger(stripeId);

        MockHttpServletResponse failed = cancel(parent, sub);

        assertThat(failed.getStatus()).as(failed.getContentAsString()).isEqualTo(500);
        MembershipSubscriptionEntity afterFailure = find(sub);
        assertThat(afterFailure.getUserCancelIntentId()).as("tx2 が失敗しても意図は残る").isNotNull();
        assertThat(afterFailure.getCancelAtPeriodEnd()).isFalse();
        verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq(stripeId),
                eq("sub-cancel-" + afterFailure.getUserCancelIntentId()));

        dropFailTrigger();
        double driftBefore = driftCount();
        String eventId = deliver("customer.subscription.updated", stripeId);

        MembershipSubscriptionEntity converged = find(sub);
        assertThat(converged.getCancelAtPeriodEnd()).isTrue();
        assertThat(converged.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(converged.getUserCancelIntentId()).isNull();
        assertThat(converged.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        assertThat(processStatus(eventId)).isEqualTo(WebhookProcessStatus.PROCESSED);
        assertThat(driftCount()).as("意図があるずれは警報しない").isEqualTo(driftBefore);
    }

    @Test
    @DisplayName("AC1: Stripe 成功後に tx2 が失敗して残った意図は、日次整合が Stripe の予約を確認して USER で確定し意図を消す")
    void AC1_tx2失敗の後日次整合で収束する() throws Exception {
        String stripeId = "sub_uci_ac1b_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        createFailTrigger(stripeId);

        assertThat(cancel(parent, sub).getStatus()).isEqualTo(500);
        assertThat(find(sub).getUserCancelIntentId()).isNotNull();

        dropFailTrigger();
        eligibilityLossService.reconcileAll();

        MembershipSubscriptionEntity converged = find(sub);
        assertThat(converged.getCancelAtPeriodEnd()).isTrue();
        assertThat(converged.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(converged.getUserCancelIntentId()).isNull();
    }

    @Test
    @DisplayName("AC1（期限）: Stripe が予約しないまま 24 時間を過ぎた意図は日次整合が消し、DB は予約なしのまま")
    void AC1_期限切れの意図は日次整合が消す() {
        String stripeId = "sub_uci_ac1e_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        UUID oldIntent = uuidV7At(Instant.now().minus(25, ChronoUnit.HOURS));
        transactionTemplate.executeWithoutResult(tx -> {
            MembershipSubscriptionEntity entity = membershipSubscriptionRepository.findById(sub).orElseThrow();
            entity.recordUserCancelIntent(oldIntent);
            membershipSubscriptionRepository.saveAndFlush(entity);
        });
        stubStripeDetail(false);

        eligibilityLossService.reconcileAll();

        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getUserCancelIntentId()).isNull();
        assertThat(after.getCancelAtPeriodEnd()).isFalse();
        assertThat(after.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2: 同じ利用者の再 DELETE → 200・同じ冪等キー
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2: tx2 失敗の後に同じ利用者が DELETE をやり直すと 200 になり、Stripe へは同じ冪等キーで送る")
    void AC2_再DELETEは同じ冪等キーで200() throws Exception {
        String stripeId = "sub_uci_ac2_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        createFailTrigger(stripeId);
        assertThat(cancel(parent, sub).getStatus()).isEqualTo(500);
        dropFailTrigger();

        MockHttpServletResponse retried = cancel(parent, sub);

        assertThat(retried.getStatus()).as(retried.getContentAsString()).isEqualTo(200);
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(stripePaymentProvider, times(2)).cancelSubscriptionAtPeriodEnd(eq(stripeId), keys.capture());
        assertThat(keys.getAllValues()).hasSize(2);
        assertThat(keys.getAllValues().get(0)).startsWith("sub-cancel-").isEqualTo(keys.getAllValues().get(1));
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isTrue();
        assertThat(after.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(after.getUserCancelIntentId()).isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3: 由来不明のずれ → ERROR＋計数・DB 不変・PROCESSED
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3: Stripe=予約中・DB=予約なしで由来が無いずれは ERROR「会費契約[STRIPE_DB_DRIFT]」と計数 +1、DB は変えず PROCESSED")
    void AC3_由来不明のずれは警報する(CapturedOutput output) {
        String stripeId = "sub_uci_ac3_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        double before = driftCount();

        String eventId = deliver("customer.subscription.updated", stripeId);

        assertThat(driftCount()).isEqualTo(before + 1.0);
        assertThat(output.getAll()).contains("会費契約[STRIPE_DB_DRIFT]");
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isFalse();
        assertThat(after.getCancelReason()).isNull();
        assertThat(after.getUserCancelIntentId()).isNull();
        assertThat(processStatus(eventId)).isEqualTo(WebhookProcessStatus.PROCESSED);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC4: tx1 と tx2 の間に updated が届く → 警報なし・最終 USER
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC4: tx1 と tx2 の間に updated が届いても警報せず、最終的に USER で確定し 200")
    void AC4_tx1とtx2の間のupdatedは警報しない() throws Exception {
        String stripeId = "sub_uci_ac4_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        String payload = stubEvent("customer.subscription.updated", stripeId);
        CountDownLatch inStripe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStripeCancel(inStripe, release);
        double before = driftCount();

        CompletableFuture<?> cancelling = CompletableFuture.supplyAsync(
                () -> membershipUserCancelService.cancel(sub, parent));
        assertThat(inStripe.await(30, TimeUnit.SECONDS)).as("Stripe 呼び出しに到達").isTrue();
        stripeWebhookService.handleWebhook(payload, "sig");
        release.countDown();
        cancelling.get(60, TimeUnit.SECONDS);

        assertThat(driftCount()).isEqualTo(before);
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isTrue();
        assertThat(after.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(after.getUserCancelIntentId()).isNull();
        assertThat(processStatus(createdEvents.get(createdEvents.size() - 1)))
                .isEqualTo(WebhookProcessStatus.PROCESSED);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC5: 適格喪失の意図・払い手退会の非終端行 → updated は何もしない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC5: 適格喪失の意図がある契約へ updated（Stripe=予約中）が来ても、警報せず DB を変えない")
    void AC5_適格喪失の意図があれば何もしない() {
        String stripeId = "sub_uci_ac5e_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        UUID eligibilityIntent = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(tx -> {
            MembershipSubscriptionEntity entity = membershipSubscriptionRepository.findById(sub).orElseThrow();
            entity.recordEligibilityCancelIntent(eligibilityIntent);
            membershipSubscriptionRepository.saveAndFlush(entity);
        });
        double before = driftCount();

        String eventId = deliver("customer.subscription.updated", stripeId);

        assertThat(driftCount()).isEqualTo(before);
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isFalse();
        assertThat(after.getEligibilityCancelIntentId()).isEqualTo(eligibilityIntent);
        assertThat(processStatus(eventId)).isEqualTo(WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("AC5: 払い手退会の作業行（非終端）がある契約へ updated（Stripe=予約中）が来ても、警報せず DB を変えない")
    void AC5_払い手退会の作業行があれば何もしない() {
        String stripeId = "sub_uci_ac5w_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        transactionTemplate.executeWithoutResult(tx ->
                cancellationRepository.saveAndFlush(MembershipPayerWithdrawalCancellationEntity.builder()
                        .subscriptionId(sub)
                        .payerUserId(parent)
                        .withdrawalAttemptAt(Instant.now())
                        .withdrawalAttemptId(UUID.randomUUID())
                        .withdrawalAttemptToken(UUID.randomUUID())
                        .stripeSubscriptionId(stripeId)
                        .status(MembershipPayerWithdrawalCancellationStatus.PENDING)
                        .attemptCount(1)
                        .scheduledAt(Instant.now())
                        .createdAt(Instant.now())
                        .updatedAt(Instant.now())
                        .build()));
        double before = driftCount();

        String eventId = deliver("customer.subscription.updated", stripeId);

        assertThat(driftCount()).isEqualTo(before);
        assertThat(find(sub).getCancelAtPeriodEnd()).isFalse();
        assertThat(processStatus(eventId)).isEqualTo(WebhookProcessStatus.PROCESSED);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC6: 払い手・後見保護者は 200（意図は確定後に消える）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC6: 払い手の保護者は 200 で USER の期末解約になり、意図は残らない")
    void AC6_払い手は200() throws Exception {
        String stripeId = "sub_uci_ac6p_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);

        MockHttpServletResponse response = cancel(parent, sub);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(objectMapper.readTree(response.getContentAsString()).at("/data/cancelAtPeriodEnd").asBoolean())
                .isTrue();
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isTrue();
        assertThat(after.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(after.getUserCancelIntentId()).isNull();
        assertThat(after.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
    }

    /**
     * 旧 {@code PaymentItemPurchaseScopeContractIT$CancelRegression}（CMP-261202-0850 AC12）の移設先。
     * 期末解約が別トランザクション（REQUIRES_NEW・行ロック）になり、テスト全体を 1 トランザクションに包む同クラスでは
     * 未コミットの契約行を待って自己デッドロックするため、非トランザクションの本クラスで同じ回帰を固定する。
     */
    @Test
    @DisplayName("AC6（回帰 CMP-261202-0850 AC12）: 子が退会して非所属になっても、承認済み保護者は子が払う継続課金を解約できる（200）")
    void AC6_子の退会後も後見保護者は解約できる() throws Exception {
        String stripeId = "sub_uci_ac6g_" + System.nanoTime();
        UUID sub = newContract(child, child, stripeId);
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :sid")
                        .setParameter("uid", child).setParameter("sid", teamId).executeUpdate());

        MockHttpServletResponse response = cancel(parent, sub);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isTrue();
        assertThat(after.getUserCancelIntentId()).isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC7・AC8: 無権原・不在・他テナント → 404 015、Stripe 不呼出、意図なし
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC7/AC8: 第三者・受益者の子・他テナント会員・不在 ID は 404 015 で、Stripe を呼ばず意図も記録しない")
    void AC7_AC8_無権原と他テナントは副作用なしの404() throws Exception {
        String stripeId = "sub_uci_ac7_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        List<Long> actors = transactionTemplate.execute(tx -> {
            Long outsider = insertUser("uci-outsider@example.com");
            Long otherTenantAdmin = insertUser("uci-other-admin@example.com");
            MembershipTestHelper.insertMembership(em, otherTenantAdmin, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, otherTenantAdmin, "ADMIN", otherTeamId, null);
            return List.of(outsider, otherTenantAdmin, child);
        });

        for (Long actor : actors) {
            MockHttpServletResponse denied = cancel(actor, sub);
            assertThat(denied.getStatus()).as(denied.getContentAsString()).isEqualTo(404);
            assertThat(objectMapper.readTree(denied.getContentAsString()).at("/error/code").asText())
                    .isEqualTo(NOT_FOUND);
        }
        MockHttpServletResponse absent = cancel(parent, UUID.randomUUID());
        assertThat(absent.getStatus()).isEqualTo(404);
        assertThat(objectMapper.readTree(absent.getContentAsString()).at("/error/code").asText()).isEqualTo(NOT_FOUND);

        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getUserCancelIntentId()).isNull();
        assertThat(after.getCancelAtPeriodEnd()).isFalse();
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC9: 誰も所有しない updated → RECEIVED のまま保留・何も触らない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC9: billing も会費契約も所有しない updated は RECEIVED のまま保留し、Stripe の読み直しもしない")
    void AC9_所有者のいないupdatedは保留する() {
        String stripeId = "sub_uci_unowned_" + System.nanoTime();
        double before = driftCount();

        String eventId = deliver("customer.subscription.updated", stripeId);

        assertThat(processStatus(eventId)).isEqualTo(WebhookProcessStatus.RECEIVED);
        verify(stripePaymentProvider, never()).retrieveSubscriptionDetail(anyString());
        assertThat(driftCount()).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC10: 解約と subscription.deleted の競合 → 最終 CANCELLED（lost update しない）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC10: 解約の Stripe 呼び出し中に customer.subscription.deleted が確定しても、最終状態は CANCELLED（上書きしない）")
    void AC10_deletedとの競合で最終はCANCELLED() throws Exception {
        String stripeId = "sub_uci_ac10_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        String payload = stubEvent("customer.subscription.deleted", stripeId);
        CountDownLatch inStripe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStripeCancel(inStripe, release);

        CompletableFuture<?> cancelling = CompletableFuture.supplyAsync(
                () -> membershipUserCancelService.cancel(sub, parent));
        assertThat(inStripe.await(30, TimeUnit.SECONDS)).as("Stripe 呼び出しに到達").isTrue();
        stripeWebhookService.handleWebhook(payload, "sig");
        release.countDown();

        assertThatThrownBy(() -> cancelling.get(60, TimeUnit.SECONDS))
                .hasRootCauseInstanceOf(com.mannschaft.app.common.BusinessException.class);
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELLED);
        assertThat(after.getUserCancelIntentId()).as("確定できない意図は消す").isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分 major-1: updated の処理中に subscription.deleted が確定 → 古い状態で上書きしない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("検分 major-1: updated が Stripe を読み直している間に customer.subscription.deleted が確定しても、最終状態は CANCELLED（webhook 経路の lost update を起こさない）")
    void updatedとdeletedの競合で最終はCANCELLED() throws Exception {
        String stripeId = "sub_uci_upd_del_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        createFailTrigger(stripeId);
        assertThat(cancel(parent, sub).getStatus()).as("tx2 失敗で意図を残す").isEqualTo(500);
        dropFailTrigger();
        assertThat(find(sub).getUserCancelIntentId()).isNotNull();

        String updated = stubEvent("customer.subscription.updated", stripeId);
        String updatedEventId = createdEvents.get(createdEvents.size() - 1);
        String deleted = stubEvent("customer.subscription.deleted", stripeId);
        CountDownLatch inStripe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStripeDetail(inStripe, release, true);

        CompletableFuture<Void> updating = CompletableFuture.runAsync(
                () -> stripeWebhookService.handleWebhook(updated, "sig"));
        assertThat(inStripe.await(30, TimeUnit.SECONDS)).as("updated が Stripe の読み直しに到達").isTrue();
        stripeWebhookService.handleWebhook(deleted, "sig");
        release.countDown();
        updating.get(60, TimeUnit.SECONDS);

        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getStatus()).as("deleted の CANCELLED を古い ACTIVE で上書きしない")
                .isEqualTo(MembershipSubscriptionStatus.CANCELLED);
        assertThat(processStatus(updatedEventId)).isEqualTo(WebhookProcessStatus.IGNORED);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分 major-2 / major-3(c): 払い手退会の復旧が意図を振り直した直後の updated → USER にしない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("検分 major-2/3(c): updated が Stripe を読んでいる間に払い手退会の取消（prepareRestore）が意図を振り直しても、USER で確定しない（払い手退会の予約・復旧中のまま）")
    void 復旧の振り直し直後のupdatedはUSERにしない() throws Exception {
        String stripeId = "sub_uci_restore_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        UUID userIntent = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(tx -> {
            MembershipSubscriptionEntity entity = membershipSubscriptionRepository.findById(sub).orElseThrow();
            entity.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
            entity.recordUserCancelIntent(userIntent);
            membershipSubscriptionRepository.saveAndFlush(entity);
            cancellationRepository.saveAndFlush(MembershipPayerWithdrawalCancellationEntity.builder()
                    .subscriptionId(sub)
                    .payerUserId(parent)
                    .withdrawalAttemptAt(Instant.now())
                    .withdrawalAttemptId(UUID.randomUUID())
                    .withdrawalAttemptToken(UUID.randomUUID())
                    .stripeSubscriptionId(stripeId)
                    .status(MembershipPayerWithdrawalCancellationStatus.SUCCEEDED)
                    .attemptCount(1)
                    .scheduledAt(Instant.now())
                    .createdAt(Instant.now())
                    .updatedAt(Instant.now())
                    .build());
        });
        String updated = stubEvent("customer.subscription.updated", stripeId);
        String eventId = createdEvents.get(createdEvents.size() - 1);
        CountDownLatch inStripe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStripeDetail(inStripe, release, true);
        double driftBefore = driftCount();

        CompletableFuture<Void> updating = CompletableFuture.runAsync(
                () -> stripeWebhookService.handleWebhook(updated, "sig"));
        assertThat(inStripe.await(30, TimeUnit.SECONDS)).as("updated が意図を控えて Stripe の読み直しに到達").isTrue();
        assertThat(payerWithdrawalTxService.prepareRestore(sub, parent)).as("復旧に着手した").isPresent();
        release.countDown();
        updating.get(60, TimeUnit.SECONDS);

        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelReason()).as("USER で確定しない")
                .isEqualTo(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        assertThat(after.getUserCancelIntentId()).as("復旧が振り直した世代のまま").isNotNull().isNotEqualTo(userIntent);
        assertThat(cancellationRepository.findBySubscriptionId(sub)).get()
                .extracting(MembershipPayerWithdrawalCancellationEntity::getStatus)
                .isEqualTo(MembershipPayerWithdrawalCancellationStatus.RESTORING);
        assertThat(processStatus(eventId)).isEqualTo(WebhookProcessStatus.PROCESSED);
        assertThat(driftCount()).as("意図がある間は警報しない").isEqualTo(driftBefore);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分 major-3(b): Stripe の確定的なエラー → 意図を消し、再試行は新しいキー
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("検分 major-3(b): Stripe が 4xx を返したら意図を消し、利用者の再試行は新しい冪等キーで送って 200 になる")
    void Stripeの4xxの後の再試行は新しいキー() throws Exception {
        String stripeId = "sub_uci_4xx_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq(stripeId), anyString()))
                .thenThrow(new com.mannschaft.app.common.BusinessException(PaymentErrorCode.STRIPE_API_ERROR,
                        new com.stripe.exception.InvalidRequestException("bad", null, "req", "invalid", 400, null)))
                .thenAnswer(inv -> new StripePaymentProvider.SubscriptionInfo(stripeId, "active", PERIOD_END_EPOCH));

        MockHttpServletResponse failed = cancel(parent, sub);
        assertThat(failed.getStatus()).as(failed.getContentAsString()).isGreaterThanOrEqualTo(400);
        assertThat(find(sub).getUserCancelIntentId()).as("確定的なエラーの意図は消す").isNull();

        MockHttpServletResponse retried = cancel(parent, sub);

        assertThat(retried.getStatus()).as(retried.getContentAsString()).isEqualTo(200);
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(stripePaymentProvider, times(2)).cancelSubscriptionAtPeriodEnd(eq(stripeId), keys.capture());
        assertThat(keys.getAllValues().get(0)).isNotEqualTo(keys.getAllValues().get(1));
        assertThat(find(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC11・AC12: 解約処理中（意図が残っている）の契約へのスキップ・再開は 409 027。無権原は 404 015 のまま
    // （アリシゼーション欠陥1: tx2 失敗の後もスキップ・再開が成功し、後で updated が無通知で解約予定を確定していた）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC11: tx2 が失敗して意図が残る契約の「今月スキップ」は 409 027 で、Stripe を呼ばず skip_until も立たない")
    void AC11_解約処理中のスキップは409() throws Exception {
        String stripeId = "sub_uci_ac11s_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        createFailTrigger(stripeId);
        assertThat(cancel(parent, sub).getStatus()).isEqualTo(500);
        dropFailTrigger();
        assertThat(find(sub).getUserCancelIntentId()).as("前提: 意図が残っている").isNotNull();

        MockHttpServletResponse skipped = operate(parent, sub, "skip");

        assertThat(skipped.getStatus()).as(skipped.getContentAsString()).isEqualTo(409);
        assertThat(objectMapper.readTree(skipped.getContentAsString()).at("/error/code").asText())
                .isEqualTo(CANCEL_IN_PROGRESS);
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getSkipUntil()).isNull();
        assertThat(after.getUserCancelIntentId()).as("拒否しても意図は消さない（収束経路に任せる）").isNotNull();
        verify(stripePaymentProvider, never()).pauseSubscriptionCollection(anyString(), Mockito.anyLong(), anyString());
    }

    @Test
    @DisplayName("AC11: 意図が残るスキップ中の契約の「再開」は 409 027（022 より先）で、Stripe を呼ばず skip_until も残る")
    void AC11_解約処理中の再開は409() throws Exception {
        String stripeId = "sub_uci_ac11r_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        UUID noSkip = newContract(child, parent, "sub_uci_ac11n_" + System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            MembershipSubscriptionEntity entity = membershipSubscriptionRepository.findById(sub).orElseThrow();
            entity.applySkipUntil(LocalDate.of(2027, 1, 31));
            entity.recordUserCancelIntent(com.mannschaft.app.common.UuidV7.generate());
            membershipSubscriptionRepository.saveAndFlush(entity);
            MembershipSubscriptionEntity other = membershipSubscriptionRepository.findById(noSkip).orElseThrow();
            other.recordUserCancelIntent(com.mannschaft.app.common.UuidV7.generate());
            membershipSubscriptionRepository.saveAndFlush(other);
        });

        Mockito.when(redisTemplate.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                org.mockito.ArgumentMatchers.argThat(keys -> keys.size() == 1
                        && keys.getFirst().startsWith("mannschaft:payment-approval-rate:"))))
                .thenReturn(1L);
        for (UUID target : List.of(sub, noSkip)) {
            MockHttpServletResponse resumed = operate(parent, target, "resume/approvals/prepare");
            assertThat(resumed.getStatus()).as(resumed.getContentAsString()).isEqualTo(409);
            assertThat(objectMapper.readTree(resumed.getContentAsString()).at("/error/code").asText())
                    .as("スキップ未適用（022）より解約処理中を先に返す").isEqualTo(CANCEL_IN_PROGRESS);
        }
        assertThat(find(sub).getSkipUntil()).isEqualTo(LocalDate.of(2027, 1, 31));
        verify(stripePaymentProvider, never()).resumeSubscriptionCollection(anyString(), anyString());
    }

    @Test
    @DisplayName("AC12: 解約処理中の契約でも、第三者・受益者の子・他テナント会員のスキップ・再開は 404 015（処理中を漏らさない）")
    void AC12_解約処理中でも無権原は404() throws Exception {
        String stripeId = "sub_uci_ac12_" + System.nanoTime();
        UUID sub = newContract(child, parent, stripeId);
        transactionTemplate.executeWithoutResult(tx -> {
            MembershipSubscriptionEntity entity = membershipSubscriptionRepository.findById(sub).orElseThrow();
            entity.applySkipUntil(LocalDate.of(2027, 1, 31));
            entity.recordUserCancelIntent(com.mannschaft.app.common.UuidV7.generate());
            membershipSubscriptionRepository.saveAndFlush(entity);
        });
        List<Long> actors = transactionTemplate.execute(tx -> {
            Long outsider = insertUser("uci-outsider12@example.com");
            Long otherTenantAdmin = insertUser("uci-other-admin12@example.com");
            MembershipTestHelper.insertMembership(em, otherTenantAdmin, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, otherTenantAdmin, "ADMIN", otherTeamId, null);
            return List.of(outsider, otherTenantAdmin, child);
        });

        for (Long actor : actors) {
            for (String op : List.of("skip", "resume")) {
                MockHttpServletResponse denied = operate(actor, sub, op);
                assertThat(denied.getStatus()).as(op + " " + denied.getContentAsString()).isEqualTo(404);
                assertThat(objectMapper.readTree(denied.getContentAsString()).at("/error/code").asText())
                        .isEqualTo(NOT_FOUND);
            }
        }
        verify(stripePaymentProvider, never()).pauseSubscriptionCollection(anyString(), Mockito.anyLong(), anyString());
        verify(stripePaymentProvider, never()).resumeSubscriptionCollection(anyString(), anyString());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletResponse cancel(Long actor, UUID subscriptionId) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor.toString(), null, List.of()));
        return mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", subscriptionId))
                .andReturn().getResponse();
    }

    /** 今月スキップ（{@code skip}）・再開（{@code resume}）を操作者として呼ぶ。 */
    private MockHttpServletResponse operate(Long actor, UUID subscriptionId, String operation) throws Exception {
        var authentication = new UsernamePasswordAuthenticationToken(actor.toString(), null, List.of());
        String session = "cancel-intent-contract-" + actor;
        // フィルタを外した契約試験で、署名済みJWT検証後のリクエスト属性とprincipalのjtiを揃える。
        authentication.setDetails(Map.of("jti", session));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/" + operation, subscriptionId)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE,
                                new VerifiedAccessToken(actor, session, Instant.now().plusSeconds(120).getEpochSecond())))
                .andReturn().getResponse();
    }

    /** Stripe の期末解約呼び出しに入ったことを知らせ、解放されるまで待つ（tx1 と tx2 の間の窓を作る）。 */
    private void blockStripeCancel(CountDownLatch inStripe, CountDownLatch release) {
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(anyString(), anyString())).thenAnswer(inv -> {
            inStripe.countDown();
            assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
            return new StripePaymentProvider.SubscriptionInfo(inv.getArgument(0), "active", PERIOD_END_EPOCH);
        });
    }

    /** Stripe の読み直しに入ったことを知らせ、解放されるまで待つ（webhook の読み直しと行ロックの間の窓を作る）。 */
    private void blockStripeDetail(CountDownLatch inStripe, CountDownLatch release, boolean cancelAtPeriodEnd) {
        when(stripePaymentProvider.retrieveSubscriptionDetail(anyString())).thenAnswer(inv -> {
            inStripe.countDown();
            assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
            return new StripePaymentProvider.SubscriptionDetail(inv.getArgument(0), "active", cancelAtPeriodEnd,
                    PERIOD_START_EPOCH, PERIOD_END_EPOCH, null, Map.of());
        });
    }

    private void stubStripeDetail(boolean cancelAtPeriodEnd) {
        when(stripePaymentProvider.retrieveSubscriptionDetail(anyString())).thenAnswer(inv ->
                new StripePaymentProvider.SubscriptionDetail(inv.getArgument(0), "active", cancelAtPeriodEnd,
                        PERIOD_START_EPOCH, PERIOD_END_EPOCH, null, Map.of()));
    }

    /** 署名検証済みとして各段の再パース結果を返すよう Stripe 境界をスタブし、payload を返す。 */
    private String stubEvent(String type, String stripeSubscriptionId) {
        String eventId = "evt_uci_" + System.nanoTime();
        String payload = "{\"id\":\"" + eventId + "\",\"object\":\"event\",\"type\":\"" + type + "\","
                + "\"livemode\":false,\"created\":1764547200,\"data\":{\"object\":{\"id\":\""
                + stripeSubscriptionId + "\",\"object\":\"subscription\",\"status\":\"active\"}}}";
        when(stripePaymentProvider.constructEvent(eq(payload), anyString()))
                .thenReturn(new StripePaymentProvider.WebhookEventInfo(type, null, null, null, stripeSubscriptionId,
                        null, null, null, null, null, null));
        when(stripePaymentProvider.constructBillingSubscriptionEvent(eq(payload), anyString()))
                .thenReturn(new StripePaymentProvider.BillingSubscriptionWebhookEventInfo(eventId, type, false,
                        null, null, stripeSubscriptionId, null, null, null));
        when(stripePaymentProvider.constructInvoiceEvent(eq(payload), anyString()))
                .thenReturn(new StripePaymentProvider.InvoiceWebhookEventInfo(eventId, type, false,
                        stripeSubscriptionId, null, null, null, null, null, null, null, null));
        createdEvents.add(eventId);
        return payload;
    }

    /** webhook を本番の受け口（{@link StripeWebhookService}）へ届け、event_id を返す。 */
    private String deliver(String type, String stripeSubscriptionId) {
        String payload = stubEvent(type, stripeSubscriptionId);
        stripeWebhookService.handleWebhook(payload, "sig");
        return createdEvents.get(createdEvents.size() - 1);
    }

    private WebhookProcessStatus processStatus(String eventId) {
        return webhookEventRepository.findByEventId(eventId).orElseThrow(() ->
                new AssertionError("stripe_webhook_events に受信記録が無い: " + eventId)).getProcessStatus();
    }

    private double driftCount() {
        Counter counter = meterRegistry.find(DRIFT_METRIC)
                .tag("direction", "stripe_ahead").tag("origin", "unknown").counter();
        return counter == null ? 0.0 : counter.count();
    }

    /** 対象の Stripe ID の行で期末解約の予約を立てる UPDATE だけを DB で失敗させる（tx2 の失敗の再現）。 */
    private void createFailTrigger(String stripeSubscriptionId) {
        dropFailTrigger();
        jdbcTemplate.execute("CREATE TRIGGER " + FAIL_TRIGGER + " BEFORE UPDATE ON membership_subscriptions "
                + "FOR EACH ROW IF NEW.stripe_subscription_id = '" + stripeSubscriptionId + "' "
                + "AND NEW.cancel_at_period_end = 1 AND OLD.cancel_at_period_end = 0 THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261203-2043 injected tx2 failure'; END IF");
    }

    private void dropFailTrigger() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + FAIL_TRIGGER);
    }

    /** 指定時刻を先頭 48 ビットに持つ UUIDv7（意図の記録時刻の判定に使う）。 */
    private static UUID uuidV7At(Instant at) {
        long msb = (at.toEpochMilli() << 16) | 0x7000L | 0x0123L;
        long lsb = 0x8000_0000_0000_0001L | (System.nanoTime() & 0x0000_FFFF_FFFF_FFFFL);
        return new UUID(msb, lsb);
    }

    private MembershipSubscriptionEntity find(UUID id) {
        return membershipSubscriptionRepository.findById(id).orElseThrow();
    }

    private UUID newContract(Long beneficiary, Long payer, String stripeSubscriptionId) {
        MembershipSubscriptionEntity entity = MembershipSubscriptionEntity.builder()
                .paymentItemId(itemId)
                .beneficiaryUserId(beneficiary)
                .payerUserId(payer)
                .scopeKind(ScopeKind.TEAM)
                .scopeId(teamId)
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY)
                .status(MembershipSubscriptionStatus.ACTIVE)
                .feePolicyKey("DEFAULT")
                .faceAmount(3_000)
                .currency("JPY")
                .stripeSubscriptionId(stripeSubscriptionId)
                .currentPeriodStart(LocalDate.of(2026, 12, 1))
                .currentPeriodEnd(LocalDate.of(2026, 12, 31))
                .cancelAtPeriodEnd(false)
                .build();
        UUID id = membershipSubscriptionRepository.saveAndFlush(entity).getId();
        createdContracts.add(id);
        return id;
    }

    private void insertGuardianLink(Long parentUserId, Long childUserId) {
        em.createNativeQuery("INSERT INTO parental_consent_links "
                        + "(id, child_user_id, parent_user_id, parent_email, token_hash, status, expires_at, approved_at, "
                        + "created_at, updated_at) "
                        + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :child, :parent, 'guardian@example.com', "
                        + "CONCAT(REPLACE(UUID(),'-',''), REPLACE(UUID(),'-','')), 'APPROVED', "
                        + "DATE_ADD(NOW(), INTERVAL 30 DAY), NOW(), NOW(), NOW())")
                .setParameter("child", childUserId).setParameter("parent", parentUserId).executeUpdate();
    }

    private Long insertUser(String baseEmail) {
        String email = baseEmail.replace("@", "-" + System.nanoTime() + "@");
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'UCI', 'テスト', 'UCI テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        createdUsers.add(id);
        return id;
    }

    private Long insertTeam(String baseName) {
        String name = baseName + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('t-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        createdTeams.add(id);
        return id;
    }

    private Long insertRecurringItem(String baseName, Long team) {
        String name = baseName + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO payment_items ("
                        + "team_id, organization_id, name, type, amount, currency, "
                        + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:tid, NULL, :name, 'MONTHLY_FEE', 1000.00, 'JPY', 1, 0, 0, 1, NOW(), NOW())")
                .setParameter("tid", team).setParameter("name", name).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        createdItems.add(id);
        return id;
    }
}
