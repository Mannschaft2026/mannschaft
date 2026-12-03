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
import org.mockito.InjectMocks;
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

    @InjectMocks
    private MembershipEligibilityLossRunner runner;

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
}
