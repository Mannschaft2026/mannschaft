package com.mannschaft.app.billing;

import com.mannschaft.app.billing.BillingPayerHandoverService.ResumeTarget;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.CancelScheduleTarget;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.ResumeContext;
import com.mannschaft.app.billing.BillingPaymentGateway.SubscriptionSnapshot;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.BDDMockito.willThrow;

/**
 * 柱③-B PR-4（CMP-260901-1538）: {@code cancel_at_period_end} の夜次照合（AC-34）と
 * {@code MANUAL_INTERVENTION} からの {@code RESUME}（AC-37）の単体テスト（試練先行）。
 *
 * <p>設計書 §3.6.1(a)・§3.6.2。いずれも<b>DB の記録を信用せず Stripe 実物と突合する</b>ことが要点であり、
 * 「DB が NULL だから未設定」と決めつけて再設定する実装は AC-34 を満たさない
 * （設定 API は成功していて DB 書き込みだけが落ちたケースを二重に叩くことになる）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("BillingPayerHandoverService: 夜次照合と MANUAL_INTERVENTION の RESUME")
class BillingPayerHandoverReconcileResumeTest {

    private static final Instant NOW = Instant.parse("2026-09-09T02:40:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Long TEAM_ID = 10L;
    private static final Long OPERATOR = 8L;
    private static final String OLD_SUB = "sub_old";
    private static final String NEW_SUB = "sub_new";

    @Mock private BillingPayerHandoverRequestRepository handoverRequestRepository;
    @Mock private BillingContractRepository billingContractRepository;
    @Mock private BillingOperationAuthorizer billingOperationAuthorizer;
    @Mock private BillingPaymentGateway billingPaymentGateway;
    @Mock private BillingPayerHandoverTxService handoverTxService;
    @Mock private BillingPayerHandoverActorOperations actorOperations;
    @Mock private RoleService roleService;
    @Mock private com.mannschaft.app.auth.service.WithdrawalStateQueryService withdrawalStateQueryService;

    private BillingPayerHandoverService service;
    private final UUID handoverId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new BillingPayerHandoverService(
                handoverRequestRepository, billingContractRepository, billingOperationAuthorizer,
                billingPaymentGateway, handoverTxService, actorOperations,
                new BillingPayerHandoverCandidateResolver(roleService),
                withdrawalStateQueryService, FIXED_CLOCK);
        ReflectionTestUtils.setField(service, "appBaseUrl", "http://localhost:3000");
    }

    private SubscriptionSnapshot snapshot(boolean cancelAtPeriodEnd) {
        return new SubscriptionSnapshot(OLD_SUB, "active", cancelAtPeriodEnd, null, null, null);
    }

    // ============================================================
    // AC-34: cancel_at_period_end の夜次照合
    // ============================================================

    @Test
    @DisplayName("AC-34: Stripe 側が既に true なら再設定せず old_cancel_scheduled_at だけ埋める（冪等）")
    void reconcile_stripeAlreadyTrue_onlyRepairsDb() {
        given(handoverTxService.loadCancelScheduleTarget(handoverId))
                .willReturn(new CancelScheduleTarget(handoverId, OLD_SUB, NOW.minusSeconds(3600)));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB)).willReturn(snapshot(true));

        service.reconcileOldCancelSchedule(handoverId);

        verify(billingPaymentGateway, never()).scheduleCancelAtPeriodEndForHandover(anyString(), any());
        verify(handoverTxService).persistOldCancelScheduledAt(eq(handoverId), any(Instant.class));
    }

    @Test
    @DisplayName("AC-34: Stripe 側が false なら設定 API を再実行してから old_cancel_scheduled_at を埋める")
    void reconcile_stripeFalse_reschedules() {
        given(handoverTxService.loadCancelScheduleTarget(handoverId))
                .willReturn(new CancelScheduleTarget(handoverId, OLD_SUB, NOW.minusSeconds(3600)));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB)).willReturn(snapshot(false));

        service.reconcileOldCancelSchedule(handoverId);

        verify(billingPaymentGateway).scheduleCancelAtPeriodEndForHandover(OLD_SUB, handoverId);
        verify(handoverTxService).persistOldCancelScheduledAt(eq(handoverId), any(Instant.class));
    }

    @Test
    @DisplayName("AC-34: Stripe を引けなかった場合は DB を書き換えない（曖昧なまま整合済みと記録しない）")
    void reconcile_snapshotUnavailable_doesNotPersist() {
        given(handoverTxService.loadCancelScheduleTarget(handoverId))
                .willReturn(new CancelScheduleTarget(handoverId, OLD_SUB, NOW.minusSeconds(3600)));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB)).willReturn(null);

        service.reconcileOldCancelSchedule(handoverId);

        verify(handoverTxService, never()).persistOldCancelScheduledAt(any(), any());
    }

    @Test
    @DisplayName("対象外（既に解決済み・終端化済み）なら Stripe を一切叩かない")
    void reconcile_noTarget_noStripeCall() {
        given(handoverTxService.loadCancelScheduleTarget(handoverId)).willReturn(null);

        service.reconcileOldCancelSchedule(handoverId);

        verify(billingPaymentGateway, never()).retrieveSubscription(anyString());
        verify(handoverTxService, never()).persistOldCancelScheduledAt(any(), any());
    }

    /** Stripe の 4xx（恒久）を実際の例外型で作る。分類は【型とステータス】で決まる。 */
    private RuntimeException stripe4xx() {
        return new BusinessException(com.mannschaft.app.payment.PaymentErrorCode.STRIPE_API_ERROR,
                new com.stripe.exception.InvalidRequestException(
                        "No such subscription", "subscription", "req_1", "resource_missing", 404, null));
    }

    /** Stripe への接続断（一時）を実際の例外型で作る。 */
    private RuntimeException stripeTransient() {
        return new BusinessException(com.mannschaft.app.payment.PaymentErrorCode.STRIPE_API_ERROR,
                new com.stripe.exception.ApiConnectionException("connection reset",
                        new java.io.IOException("reset")));
    }

    @Test
    @DisplayName("P1-3: Stripe が 4xx を返したら【猶予内でも】即 MANUAL_INTERVENTION へ倒す"
            + "（恒久失敗を3日間も再試行しない）")
    void reconcile_permanent4xx_escalatesImmediately() {
        // 承諾からまだ1時間しか経っていない＝時間の上限には全く達していない。
        given(handoverTxService.loadCancelScheduleTarget(handoverId))
                .willReturn(new CancelScheduleTarget(handoverId, OLD_SUB, NOW.minusSeconds(3600)));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB)).willReturn(snapshot(false));
        willThrow(stripe4xx())
                .given(billingPaymentGateway).scheduleCancelAtPeriodEndForHandover(OLD_SUB, handoverId);

        service.reconcileOldCancelSchedule(handoverId);

        verify(handoverTxService).markManualIntervention(handoverId);
        // 曖昧なまま「整合済み」と記録してはならない（記録すると以後の抽出から外れる）。
        verify(handoverTxService, never()).persistOldCancelScheduledAt(any(), any());
    }

    @Test
    @DisplayName("P1-3: 接続断（一時）は分類では倒れず、上限（3日）超過に限って MANUAL_INTERVENTION へ倒す")
    void reconcile_transientAfterDeadline_escalatesByTimeCapOnly() {
        given(handoverTxService.loadCancelScheduleTarget(handoverId))
                .willReturn(new CancelScheduleTarget(handoverId, OLD_SUB,
                        NOW.minus(java.time.Duration.ofDays(4))));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB)).willReturn(snapshot(false));
        willThrow(stripeTransient())
                .given(billingPaymentGateway).scheduleCancelAtPeriodEndForHandover(OLD_SUB, handoverId);

        service.reconcileOldCancelSchedule(handoverId);

        verify(handoverTxService).markManualIntervention(handoverId);
    }

    @Test
    @DisplayName("P1-3: 接続断（一時）で猶予内なら状態を変えず例外を上げる（自動回復の余地を残す）")
    void reconcile_transientWithinDeadline_doesNotEscalate() {
        given(handoverTxService.loadCancelScheduleTarget(handoverId))
                .willReturn(new CancelScheduleTarget(handoverId, OLD_SUB, NOW.minusSeconds(3600)));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB)).willReturn(snapshot(false));
        willThrow(stripeTransient())
                .given(billingPaymentGateway).scheduleCancelAtPeriodEndForHandover(OLD_SUB, handoverId);

        assertThatThrownBy(() -> service.reconcileOldCancelSchedule(handoverId))
                .isInstanceOf(BusinessException.class);

        verify(handoverTxService, never()).markManualIntervention(any());
        verify(handoverTxService, never()).persistOldCancelScheduledAt(any(), any());
    }

    // ============================================================
    // P1-6 / AC-20: SWITCHING 滞留と追加認証の期限処理
    // ============================================================

    @Test
    @DisplayName("AC-20: 承諾から24時間を過ぎても pending_setup_intent 未解決なら"
            + "【旧期末を待たずに】FAILED 確定し、新サブスク取消と旧の差し戻しを行う")
    void stalledSwitching_unresolvedAuth_failsBeforePeriodEnd() {
        given(handoverTxService.loadStalledSwitchingTarget(handoverId))
                .willReturn(new BillingPayerHandoverTxService.StalledSwitchingTarget(
                        handoverId, OLD_SUB, NEW_SUB, NOW.minus(java.time.Duration.ofDays(2)), 8L));
        given(billingPaymentGateway.retrieveSubscription(NEW_SUB))
                .willReturn(new SubscriptionSnapshot(NEW_SUB, "trialing", false, null, null, "seti_1"));
        given(handoverTxService.failStalledSwitchingAndRenotify(handoverId)).willReturn(true);
        given(handoverTxService.finalizeFailure(handoverId, true)).willReturn(true);

        service.reconcileStalledSwitching(handoverId);

        // ★CAS を先に取り、そのあとで Stripe を変更し、【後始末が終わってから】再要求を作る
        //   （PR-4 Codex検分2巡目 P1-1・3巡目 P1-2）。
        InOrder order = inOrder(handoverTxService, billingPaymentGateway);
        order.verify(handoverTxService).failStalledSwitchingAndRenotify(handoverId);
        order.verify(billingPaymentGateway).cancelHandoverNewSubscription(NEW_SUB, handoverId);
        // ★旧期末より前なので差し戻しが有効に効く（期末到達後だと復旧できない）。
        order.verify(billingPaymentGateway).revertCancelAtPeriodEndForHandover(OLD_SUB, handoverId);
        order.verify(handoverTxService).finalizeFailure(handoverId, true);

    }

    @Test
    @DisplayName("P1-1: CAS に負けた（別 worker が先に状態を進めた）ときは Stripe に一切触れない"
            + "——触ると DB=COMPLETED なのに Stripe だけ取消済みという乖離が残る")
    void stalledSwitching_casLost_doesNotTouchStripe() {
        given(handoverTxService.loadStalledSwitchingTarget(handoverId))
                .willReturn(new BillingPayerHandoverTxService.StalledSwitchingTarget(
                        handoverId, OLD_SUB, NEW_SUB, NOW.minus(java.time.Duration.ofDays(2)), 8L));
        given(billingPaymentGateway.retrieveSubscription(NEW_SUB))
                .willReturn(new SubscriptionSnapshot(NEW_SUB, "trialing", false, null, null, "seti_1"));
        // 別 worker が先に COMPLETED まで進めた＝CAS は拒否する。
        given(handoverTxService.failStalledSwitchingAndRenotify(handoverId)).willReturn(false);

        assertThat(service.reconcileStalledSwitching(handoverId)).isFalse();

        verify(billingPaymentGateway, never()).cancelHandoverNewSubscription(anyString(), any());
        verify(billingPaymentGateway, never()).revertCancelAtPeriodEndForHandover(anyString(), any());
    }

    @Test
    @DisplayName("P1-6: 認証が完了していれば滞留していても終端化しない（DB の滞留だけで判断しない）")
    void stalledSwitching_authResolved_doesNotFail() {
        given(handoverTxService.loadStalledSwitchingTarget(handoverId))
                .willReturn(new BillingPayerHandoverTxService.StalledSwitchingTarget(
                        handoverId, OLD_SUB, NEW_SUB, NOW.minus(java.time.Duration.ofDays(2)), 8L));
        given(billingPaymentGateway.retrieveSubscription(NEW_SUB))
                .willReturn(new SubscriptionSnapshot(NEW_SUB, "trialing", true, null, null, null));

        service.reconcileStalledSwitching(handoverId);

        verify(handoverTxService, never()).failStalledSwitchingAndRenotify(any());
        verify(billingPaymentGateway, never()).cancelHandoverNewSubscription(anyString(), any());
        // ★P1-3: 認証完了を記録し、以後この照合の抽出対象から外す
        //   （外さないと状態が変わらない正常行が上限を埋め、認証未解決行を飢餓させる）。
        verify(handoverTxService).markSetupIntentVerified(handoverId);
    }

    @Test
    @DisplayName("P1-6: 新サブスクを Stripe から引けない間は状態を変えない（曖昧なまま終端化しない）")
    void stalledSwitching_snapshotUnavailable_doesNothing() {
        given(handoverTxService.loadStalledSwitchingTarget(handoverId))
                .willReturn(new BillingPayerHandoverTxService.StalledSwitchingTarget(
                        handoverId, OLD_SUB, NEW_SUB, NOW.minus(java.time.Duration.ofDays(2)), 8L));
        given(billingPaymentGateway.retrieveSubscription(NEW_SUB)).willReturn(null);

        service.reconcileStalledSwitching(handoverId);

        verify(handoverTxService, never()).failStalledSwitchingAndRenotify(any());
        verify(billingPaymentGateway, never()).cancelHandoverNewSubscription(anyString(), any());
    }

    // ============================================================
    // AC-37: RESUME
    // ============================================================

    @Test
    @DisplayName("AC-37: RESUME→SWITCHING は状態を SWITCHING に戻すだけで Stripe を触らない")
    void resume_toSwitching_localOnly() {
        given(actorOperations.loadResumeContext(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR))
                .willReturn(new ResumeContext(handoverId, OLD_SUB, NEW_SUB));

        service.resumeManualIntervention(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR,
                ResumeTarget.SWITCHING, false);

        verify(actorOperations).resumeToSwitching(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR);
        verify(billingPaymentGateway, never()).revertCancelAtPeriodEndForHandover(anyString(), any());
        verify(handoverTxService, never()).markFailedPendingCleanup(any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void changedCardWaitsForTheNextApprovalGenerationBeforeSending() {
        UUID oldApprovalId = UUID.randomUUID();
        UUID newApprovalId = UUID.randomUUID();
        var due = NOW.plusSeconds(86_400);
        var contractId = UUID.randomUUID();
        var context = new BillingPayerHandoverTxService.RevertContext(contractId, 1L, OLD_SUB, "cus", NOW, null);
        var newContext = new BillingPayerHandoverTxService.RevertContext(
                contractId, 1L, OLD_SUB, "cus", NOW, oldApprovalId);
        var oldQuote = quote("pm_old", 3800L);
        var newQuote = quote("pm_new", 4100L);
        var actor = new com.mannschaft.app.auth.service.PaymentApprovalActor(OPERATOR, "session");
        var oldApproval = new BillingHandoverRevertApproval(oldApprovalId, actor, context, oldQuote, due);
        var newApproval = new BillingHandoverRevertApproval(newApprovalId, actor, newContext, newQuote, due);
        given(actorOperations.reserveApprovedReversion(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, oldApproval))
                .willReturn(new ResumeContext(handoverId, OLD_SUB, NEW_SUB));
        given(actorOperations.reserveApprovedReversion(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, newApproval))
                .willReturn(new ResumeContext(handoverId, OLD_SUB, NEW_SUB));
        var oldIntent = new BillingPayerHandoverTxService.RevertIntent(oldApprovalId, OLD_SUB, "cus",
                quoteHash(oldQuote, due), false, false, due);
        var newIntent = new BillingPayerHandoverTxService.RevertIntent(newApprovalId, OLD_SUB, "cus",
                quoteHash(newQuote, due), false, false, due);
        var pausedIntent = new BillingPayerHandoverTxService.RevertIntent(oldApprovalId, OLD_SUB, "cus",
                quoteHash(oldQuote, due), false, true, due);
        given(handoverTxService.loadRevertIntent(handoverId)).willReturn(
                java.util.Optional.of(oldIntent), java.util.Optional.of(pausedIntent), java.util.Optional.of(newIntent));
        given(billingPaymentGateway.previewCancelResume(OLD_SUB, "cus")).willReturn(newQuote);
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB))
                .willReturn(new SubscriptionSnapshot(OLD_SUB, "active", true, NOW, due, null));
        given(actorOperations.advanceUnsentReversion(handoverId, oldApprovalId, true)).willReturn(true);
        given(actorOperations.advanceUnsentReversion(handoverId, newApprovalId, false)).willReturn(true);
        given(billingPaymentGateway.hasAppliedHandoverRevert(OLD_SUB, "cus", newApprovalId, due)).willReturn(true);
        given(handoverTxService.finalizeApprovedReversion(handoverId, newApprovalId)).willReturn(true);

        assertThatThrownBy(() -> service.resumeWithApprovedReversion(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, oldApproval))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode())
                                .isEqualTo(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED));
        verify(billingPaymentGateway, never()).revertApprovedHandoverCancel(anyString(), any(), any());
        verify(handoverTxService, never()).finalizeApprovedReversion(any(), any());

        service.resumeWithApprovedReversion(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, newApproval);
        verify(billingPaymentGateway).revertApprovedHandoverCancel(OLD_SUB, handoverId, newApprovalId);
        verify(handoverTxService).finalizeApprovedReversion(handoverId, newApprovalId);
        verify(handoverTxService, never()).finalizeApprovedReversion(handoverId, oldApprovalId);
        verify(handoverTxService, never()).finalizeFailure(any(), anyBoolean());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = true)
    void nightCleanupUsesStrictPositiveEvidenceWhenPriorDispatchIsPossible(Boolean dispatched) {
        UUID approvalId = UUID.randomUUID();
        var due = NOW.plusSeconds(86_400);
        given(handoverTxService.loadFailureCleanupTarget(handoverId)).willReturn(
                new BillingPayerHandoverTxService.FailureCleanupTarget(handoverId, OLD_SUB, NEW_SUB,
                        true, false, approvalId));
        given(handoverTxService.loadRevertIntent(handoverId)).willReturn(java.util.Optional.of(
                new BillingPayerHandoverTxService.RevertIntent(approvalId, OLD_SUB, "cus", "quote-hash",
                        dispatched, false, due)));
        given(billingPaymentGateway.hasAppliedHandoverRevert(OLD_SUB, "cus", approvalId, due)).willReturn(false, true);
        given(handoverTxService.finalizeApprovedReversion(handoverId, approvalId)).willReturn(true);

        assertThat(service.retryFailureCleanup(handoverId)).isFalse();
        verify(handoverTxService, never()).finalizeApprovedReversion(any(), any());
        assertThat(service.retryFailureCleanup(handoverId)).isTrue();
        verify(billingPaymentGateway, never()).previewCancelResume(anyString(), anyString());
        verify(billingPaymentGateway, never()).revertApprovedHandoverCancel(anyString(), any(), any());
        verify(billingPaymentGateway, never()).revertCancelAtPeriodEndForHandover(anyString(), any());
        verify(handoverTxService).finalizeApprovedReversion(handoverId, approvalId);
    }

    @Test
    void staleCleanupGenerationDoesNotTouchStripeOrCloseTheReplacement() {
        UUID oldApprovalId = UUID.randomUUID();
        UUID newApprovalId = UUID.randomUUID();
        given(handoverTxService.loadFailureCleanupTarget(handoverId)).willReturn(
                new BillingPayerHandoverTxService.FailureCleanupTarget(handoverId, OLD_SUB, NEW_SUB,
                        true, false, oldApprovalId));
        given(handoverTxService.loadRevertIntent(handoverId)).willReturn(java.util.Optional.of(
                new BillingPayerHandoverTxService.RevertIntent(newApprovalId, OLD_SUB, "cus", "quote-hash",
                        false, false, NOW.plusSeconds(86_400))));

        assertThat(service.retryFailureCleanup(handoverId)).isFalse();
        org.mockito.Mockito.verifyNoInteractions(billingPaymentGateway);
        verify(handoverTxService, never()).finalizeApprovedReversion(any(), any());
    }

    @Test
    void nightCleanupDoesNotSendWhenCurrentPermissionBlocksTheUnsentGeneration() {
        UUID approvalId = UUID.randomUUID();
        Instant due = NOW.plusSeconds(86_400);
        var currentQuote = quote("pm", 3800L);
        given(handoverTxService.loadFailureCleanupTarget(handoverId)).willReturn(
                new BillingPayerHandoverTxService.FailureCleanupTarget(handoverId, OLD_SUB, NEW_SUB,
                        true, false, approvalId));
        given(handoverTxService.loadRevertIntent(handoverId)).willReturn(java.util.Optional.of(
                new BillingPayerHandoverTxService.RevertIntent(approvalId, OLD_SUB, "cus",
                        quoteHash(currentQuote, due), false, false, due)));
        given(billingPaymentGateway.retrieveSubscription(OLD_SUB))
                .willReturn(new SubscriptionSnapshot(OLD_SUB, "active", true, NOW, due, null));
        given(billingPaymentGateway.previewCancelResume(OLD_SUB, "cus")).willReturn(currentQuote);
        given(actorOperations.advanceUnsentReversion(handoverId, approvalId, false)).willReturn(false);

        assertThat(service.retryFailureCleanup(handoverId)).isFalse();
        verify(actorOperations).advanceUnsentReversion(handoverId, approvalId, false);
        verify(billingPaymentGateway, never()).revertApprovedHandoverCancel(anyString(), any(), any());
        verify(handoverTxService, never()).finalizeApprovedReversion(any(), any());
    }

    @Test
    void automaticCleanupReturnsItsFinalizationResultToTheBatch() {
        given(handoverTxService.loadFailureCleanupTarget(handoverId)).willReturn(
                new BillingPayerHandoverTxService.FailureCleanupTarget(handoverId, OLD_SUB, NEW_SUB,
                        true, true, null));
        given(handoverTxService.finalizeFailure(handoverId, true)).willReturn(false, true);

        assertThat(service.retryFailureCleanup(handoverId)).isFalse();
        assertThat(service.retryFailureCleanup(handoverId)).isTrue();
    }

    private com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote quote(String method, long amount) {
        return new com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote(
                OLD_SUB, "cus", method, "visa", "4242", "jpy", amount, amount, 0L, 1L, 2L, java.util.List.of());
    }

    private String quoteHash(com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote quote, Instant due) {
        return new com.mannschaft.app.common.token.SecretTokenVault().hash(
                BillingHandoverRevertApproval.quoteContents(quote, due));
    }

    @Test
    @DisplayName("AC-37: RESUME→FAILED（差し戻しなし）は運用者の判断どおり旧サブスクの予約に触れない")
    void resume_toFailed_withoutRevert() {
        given(actorOperations.loadResumeContext(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR))
                .willReturn(new ResumeContext(handoverId, OLD_SUB, NEW_SUB));
        given(actorOperations.reserveManualFailure(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR)).willReturn(true);

        service.resumeManualIntervention(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR,
                ResumeTarget.FAILED, false);

        verify(billingPaymentGateway, never()).revertCancelAtPeriodEndForHandover(anyString(), any());
        // ★「差し戻さない」という判断も永続化する（5巡目 P1-2）。
        verify(actorOperations).reserveManualFailure(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR);
    }

    @Test
    @DisplayName("P1-1: RESUME→FAILED も CAS 先行——CAS に負けたら Stripe に触れない")
    void resume_toFailed_casLost_doesNotTouchStripe() {
        given(actorOperations.loadResumeContext(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR))
                .willReturn(new ResumeContext(handoverId, OLD_SUB, NEW_SUB));
        // 別 worker が先に状態を進めた＝CAS は拒否する。
        given(actorOperations.reserveManualFailure(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR)).willReturn(false);

        service.resumeManualIntervention(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR,
                ResumeTarget.FAILED, false);

        verify(billingPaymentGateway, never()).cancelHandoverNewSubscription(anyString(), any());
        verify(billingPaymentGateway, never()).revertCancelAtPeriodEndForHandover(anyString(), any());
        verify(handoverTxService, never()).finalizeFailure(any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("P1-2: 後始末が落ちたら完了を記録しない（FAILED のまま old_cancel_scheduled_at を残し夜次で回収）")
    void resume_toFailed_cleanupFails_doesNotFinish() {
        given(actorOperations.loadResumeContext(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR))
                .willReturn(new ResumeContext(handoverId, OLD_SUB, NEW_SUB));
        given(actorOperations.reserveManualFailure(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR)).willReturn(true);
        willThrow(stripeTransient())
                .given(billingPaymentGateway).cancelHandoverNewSubscription(NEW_SUB, handoverId);

        assertThatThrownBy(() -> service.resumeManualIntervention(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR, ResumeTarget.FAILED, false))
                .isInstanceOf(BusinessException.class);

        verify(handoverTxService, never()).finalizeFailure(any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("AC-37: MANUAL_INTERVENTION 以外からの RESUME は拒否される（Tx 層の検証が伝播する）")
    void resume_rejectedWhenNotManualIntervention() {
        given(actorOperations.loadResumeContext(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR))
                .willThrow(new BusinessException(EntitlementErrorCode.HANDOVER_NOT_RESUMABLE));

        assertThatThrownBy(() -> service.resumeManualIntervention(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, OPERATOR, ResumeTarget.SWITCHING, false))
                .isInstanceOf(BusinessException.class);

        verify(actorOperations, never()).resumeToSwitching(any(), any(), any(), any());
    }
}
