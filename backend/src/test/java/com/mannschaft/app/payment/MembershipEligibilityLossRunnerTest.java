package com.mannschaft.app.payment;

import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.EvaluationContext;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.Outcome;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService.ApplyOutcome;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService.Snapshot;
import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate;
import com.mannschaft.app.payment.service.PaymentBeneficiarySettingService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261203-1520 検分指摘 S4（N+1 の解消）・M1（復旧中は処理しない）・S1（意図が残った適格者の取り消し）の
 * オーケストレーションの単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipEligibilityLossRunner 単体テスト（CMP-261203-1520）")
class MembershipEligibilityLossRunnerTest {

    @Mock private MembershipEligibilityLossTxService txService;
    @Mock private PaymentBeneficiaryEligibilityGate eligibilityGate;
    @Mock private PaymentBeneficiarySettingService settingService;
    @Mock private StripePaymentProvider stripePaymentProvider;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;

    private MembershipEligibilityLossRunner runner;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        runner = new MembershipEligibilityLossRunner(txService, eligibilityGate, settingService, stripePaymentProvider,
                teamService, organizationService, java.time.Clock.systemUTC());
    }

    private static Snapshot snapshot(UUID id, Long beneficiary, boolean scheduled,
                                     MembershipSubscriptionCancelReason reason, UUID intent, boolean restoring) {
        return new Snapshot(id, beneficiary, ScopeKind.TEAM, 50L, scheduled, reason, "sub_" + id, intent, restoring);
    }

    @Test
    @DisplayName("S4: 同じスコープの契約を続けて評価しても、スコープの存続と「会員のみ」設定は 1 回しか引かない")
    void スコープ単位の問い合わせはキャッシュする() {
        EvaluationContext context = new EvaluationContext(Set.of());
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        when(settingService.isMemberOnly(50L, null)).thenReturn(true);
        when(eligibilityGate.isBeneficiaryEligible(anyLong(), eq(50L), isNull(), eq(true))).thenReturn(true);
        for (long user = 1; user <= 3; user++) {
            UUID id = UUID.randomUUID();
            when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, user, false, null, null, false)));
            assertThat(runner.process(id, context)).isEqualTo(Outcome.ELIGIBLE);
        }

        verify(teamService, times(1)).findTeamSummary(50L);
        verify(settingService, times(1)).isMemberOnly(50L, null);
    }

    @Test
    @DisplayName("M1: 払い手退会の復旧が進行中の契約は、Stripe も DB も触らず DEFERRED（次回の再判定へ）")
    void 復旧中は先送りする() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L,
                true, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL, null, true)));
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.empty());

        assertThat(runner.process(id, context)).isEqualTo(Outcome.DEFERRED);

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(txService, never()).prepareIntent(any());
        verify(txService, never()).apply(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("S1: 意図が残っていて DB は未予約のまま適格に戻った契約は、Stripe へ false を発行して意図を消す")
    void 意図が残った適格者はStripeを戻す() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L, false, null, intent, false)));
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        when(settingService.isMemberOnly(50L, null)).thenReturn(true);
        when(eligibilityGate.isBeneficiaryEligible(anyLong(), eq(50L), isNull(), eq(true))).thenReturn(true);

        assertThat(runner.process(id, context)).isEqualTo(Outcome.ELIGIBLE);

        verify(stripePaymentProvider).revertSubscriptionCancelAtPeriodEnd(eq("sub_" + id), anyString());
        verify(txService).clearIntent(id, intent);
    }

    @Test
    @DisplayName("CMP-261203-2043 検分 minor: 取り消しの間に利用者の解約が Stripe へ発行中（意図あり・DB は未予約）なら true を送り直す")
    void 取り消しの間に利用者解約の意図があればtrueを送り直す() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        Snapshot before = snapshot(id, 1L, false, null, intent, false);
        Snapshot afterRevert = new Snapshot(id, 1L, ScopeKind.TEAM, 50L, false, null, "sub_" + id, intent, false,
                UUID.randomUUID());
        when(txService.snapshot(id)).thenReturn(Optional.of(before), Optional.of(afterRevert));
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        when(settingService.isMemberOnly(50L, null)).thenReturn(true);
        when(eligibilityGate.isBeneficiaryEligible(anyLong(), eq(50L), isNull(), eq(true))).thenReturn(true);

        assertThat(runner.process(id, context)).isEqualTo(Outcome.ELIGIBLE);

        verify(stripePaymentProvider).revertSubscriptionCancelAtPeriodEnd(eq("sub_" + id), anyString());
        verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq("sub_" + id),
                org.mockito.ArgumentMatchers.startsWith("sub-elig-reassert-"));
        verify(txService).clearIntent(id, intent);
    }

    @Test
    @DisplayName("S1: 意図が残っていても DB が払い手退会由来で予約済みなら Stripe は戻さない（意図だけ消す）")
    void 払い手退会の予約は戻さない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L,
                true, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL, intent, false)));
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        when(settingService.isMemberOnly(50L, null)).thenReturn(true);
        when(eligibilityGate.isBeneficiaryEligible(anyLong(), eq(50L), isNull(), eq(true))).thenReturn(true);

        assertThat(runner.process(id, context)).isEqualTo(Outcome.ELIGIBLE);

        verify(stripePaymentProvider, never()).revertSubscriptionCancelAtPeriodEnd(anyString(), anyString());
        verify(txService).clearIntent(id, intent);
    }

    @Test
    @DisplayName("非適格なら、意図を永続化してから世代付きの冪等キーで Stripe を呼び、確定に意図を渡す")
    void 非適格は意図を永続化してからStripeを呼ぶ() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L, false, null, null, false)));
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", true)));
        when(txService.prepareIntent(id)).thenReturn(Optional.of(intent));
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_" + id), anyString()))
                .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_" + id, "active", 1_801_440_000L));
        when(txService.apply(id, 1L, 1_801_440_000L, intent)).thenReturn(ApplyOutcome.APPLIED);

        assertThat(runner.process(id, context)).isEqualTo(Outcome.SCHEDULED);

        verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq("sub_" + id),
                org.mockito.ArgumentMatchers.startsWith("sub-elig-cancel-" + intent + "-"));
    }

    // ════════════════════════════════════════════════════════════════
    // 再検分（3 回目）: MF-A（突き合わせを意図に載せる）・SF-D・SF-E
    // ════════════════════════════════════════════════════════════════

    private static com.mannschaft.app.common.BusinessException stripeError(int status, String code) {
        return new com.mannschaft.app.common.BusinessException(PaymentErrorCode.STRIPE_API_ERROR,
                new com.stripe.exception.InvalidRequestException("No such subscription", null, "req_1", code, status,
                        null));
    }

    private static StripePaymentProvider.SubscriptionDetail detail(String id, String status, boolean cancelAtPeriodEnd) {
        return new StripePaymentProvider.SubscriptionDetail(id, status, cancelAtPeriodEnd, null, 1_801_440_000L,
                null, java.util.Map.of());
    }

    private void stubIneligibleTeam() {
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", true)));
    }

    private void stubEligibleTeam() {
        when(teamService.findTeamSummary(50L)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        when(settingService.isMemberOnly(50L, null)).thenReturn(true);
        when(eligibilityGate.isBeneficiaryEligible(anyLong(), eq(50L), isNull(), eq(true))).thenReturn(true);
    }

    private static MembershipEligibilityLossTxService.ResyncTicket ticket(UUID intent, boolean created) {
        return new MembershipEligibilityLossTxService.ResyncTicket(intent, created);
    }

    private Snapshot reservedByUser(UUID id) {
        return snapshot(id, 1L, true, MembershipSubscriptionCancelReason.USER, null, false);
    }

    @Test
    @DisplayName("MF-A: 日次の突き合わせは Stripe を先に読み、ずれのときだけ意図を記録して新しいキーで true を送り、自分で作った意図を消す")
    void 突き合わせはずれのときだけ意図に載せる() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(txService.prepareResync(id)).thenReturn(Optional.of(ticket(intent, true)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id))
                .thenReturn(detail("sub_" + id, "active", false));

        runner.process(id, context, true);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(txService, stripePaymentProvider);
        order.verify(stripePaymentProvider).retrieveSubscriptionDetail("sub_" + id);
        order.verify(txService).prepareResync(id);
        order.verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq("sub_" + id),
                org.mockito.ArgumentMatchers.startsWith("sub-elig-resync-" + id + "-"));
        order.verify(txService).clearIntent(id, intent);
    }

    @Test
    @DisplayName("4 回目 SF: Stripe と揃っている契約には、意図の記録（書き込み・ロック）も true の送信もしない")
    void 揃っていれば書き込みもロックもしない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id))
                .thenReturn(detail("sub_" + id, "active", true));

        runner.process(id, context, true);

        verify(txService, never()).prepareResync(any());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
    }

    @Test
    @DisplayName("MF-A: ずれを見つけたあと、ロック下の再確認で空（復旧が確定した・予約が外れた）なら true を送らない")
    void 再確認で空なら送らない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id))
                .thenReturn(detail("sub_" + id, "active", false));
        when(txService.prepareResync(id)).thenReturn(Optional.empty());

        runner.process(id, context, true);

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(txService, never()).clearIntent(any(), any());
    }

    @Test
    @DisplayName("4 回目 SF: 既存の意図（別の発行が使っている）を使い回しただけなら、突き合わせは消さない")
    void 既存の意図は消さない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID existing = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id))
                .thenReturn(detail("sub_" + id, "active", false));
        when(txService.prepareResync(id)).thenReturn(Optional.of(ticket(existing, false)));

        runner.process(id, context, true);

        verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq("sub_" + id),
                org.mockito.ArgumentMatchers.startsWith("sub-elig-resync-"));
        verify(txService, never()).clearIntent(eq(id), eq(existing));
    }

    @Test
    @DisplayName("SF-E: Stripe が incomplete_expired なら true を送らず、意図も作らない（WARN のみ）")
    void incomplete_expiredには送らない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id))
                .thenReturn(detail("sub_" + id, "incomplete_expired", false));

        runner.process(id, context, true);

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(txService, never()).prepareResync(any());
        assertThat(context.consecutiveStripeFailures()).isZero();
    }

    @Test
    @DisplayName("SF-E: 突き合わせで Stripe が 404（不在）なら true を送らず、障害として数えない")
    void 取得が404なら障害として数えない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id)).thenThrow(stripeError(404, "resource_missing"));

        runner.process(id, context, true);

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(txService, never()).prepareResync(any());
        assertThat(context.consecutiveStripeFailures()).isZero();
    }

    @Test
    @DisplayName("SF-D: 突き合わせが失敗しても適格の判定は続き、払い手退会由来の予約を ELIGIBILITY_LOST へ上書きできる")
    void 突き合わせの失敗は判定を止めない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID cancelIntent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L,
                true, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL, null, false)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id)).thenThrow(stripeError(500, null));
        stubIneligibleTeam();
        when(txService.prepareIntent(id)).thenReturn(Optional.of(cancelIntent));
        when(txService.apply(id, 1L, null, cancelIntent)).thenReturn(ApplyOutcome.APPLIED);

        assertThat(runner.process(id, context, true)).isEqualTo(Outcome.SCHEDULED);

        verify(txService).apply(id, 1L, null, cancelIntent);
    }

    @Test
    @DisplayName("SF-D: 突き合わせの失敗は連続失敗として数え、成功した Stripe 呼び出しで 0 に戻る")
    void 失敗を数え成功で戻る() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(reservedByUser(id)));
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_" + id)).thenThrow(stripeError(500, null));

        runner.process(id, context, true);
        assertThat(context.consecutiveStripeFailures()).isEqualTo(1);

        org.mockito.Mockito.doReturn(detail("sub_" + id, "active", true))
                .when(stripePaymentProvider).retrieveSubscriptionDetail("sub_" + id);
        runner.process(id, context, true);
        assertThat(context.consecutiveStripeFailures()).isZero();
    }

    @Test
    @DisplayName("SF-E: 通常の判定で Stripe が 404 なら、予約もせず（apply しない）再試行もせず、意図を消して NOT_APPLICABLE")
    void 発行が404なら予約せず再試行もしない() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L, false, null, null, false)));
        stubIneligibleTeam();
        when(txService.prepareIntent(id)).thenReturn(Optional.of(intent));
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_" + id), anyString()))
                .thenThrow(stripeError(404, "resource_missing"));

        assertThat(runner.process(id, context)).isEqualTo(Outcome.NOT_APPLICABLE);

        verify(txService).clearIntent(id, intent);
        verify(txService, never()).apply(any(), anyLong(), any(), any());
        assertThat(context.consecutiveStripeFailures()).isZero();
    }

    @Test
    @DisplayName("通常の判定で Stripe が 5xx なら FAILED（次回に再試行）で、連続失敗として数える")
    void 発行が5xxなら失敗として数える() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L, false, null, null, false)));
        stubIneligibleTeam();
        when(txService.prepareIntent(id)).thenReturn(Optional.of(UUID.randomUUID()));
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_" + id), anyString()))
                .thenThrow(stripeError(500, null));

        assertThat(runner.process(id, context)).isEqualTo(Outcome.FAILED);

        assertThat(context.consecutiveStripeFailures()).isEqualTo(1);
    }

    @Test
    @DisplayName("SF-E: 適格に戻った契約の Stripe 取り消しが 404 でも、再試行せず意図を消す")
    void 取り消しが404でも意図を消す() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L, false, null, intent, false)));
        stubEligibleTeam();
        when(stripePaymentProvider.revertSubscriptionCancelAtPeriodEnd(eq("sub_" + id), anyString()))
                .thenThrow(stripeError(404, "resource_missing"));

        assertThat(runner.process(id, context)).isEqualTo(Outcome.ELIGIBLE);

        verify(txService).clearIntent(id, intent);
    }

    @Test
    @DisplayName("nit: 復旧（RESTORING）が進行中の契約では経過時間を読み、監視（ERROR ログ）の判断に使う")
    void 復旧中は経過時間を読む() {
        EvaluationContext context = new EvaluationContext(Set.of());
        UUID id = UUID.randomUUID();
        when(txService.snapshot(id)).thenReturn(Optional.of(snapshot(id, 1L,
                true, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL, null, true)));
        when(txService.findRestoringSince(id)).thenReturn(Optional.of(java.time.Instant.now().minusSeconds(7_200)));
        stubIneligibleTeam();

        assertThat(runner.process(id, context, true)).isEqualTo(Outcome.DEFERRED);

        verify(txService, times(1)).findRestoringSince(id);
        verify(txService, never()).prepareResync(any());
    }
}
