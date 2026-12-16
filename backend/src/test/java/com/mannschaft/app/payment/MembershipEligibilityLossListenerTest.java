package com.mannschaft.app.payment;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.organization.event.OrganizationArchivedEvent;
import com.mannschaft.app.organization.event.OrganizationDeletedEvent;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.event.MembershipEligibilityLossListener;
import com.mannschaft.app.payment.event.MembershipEligibilityScopeChangedEvent;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.team.event.TeamArchivedEvent;
import com.mannschaft.app.team.event.TeamDeletedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261203-1520 §1（トリガー）: {@link MembershipEligibilityLossListener} が各きっかけを再判定へ正しく写像することの単体テスト。
 *
 * <p>イベントは「再判定のきっかけ」にすぎず、判定そのものは {@link MembershipEligibilityLossService} が行う。
 * TeamMemberRemovedEvent は MembershipEndedEvent と重複するため購読しない（二重処理の防止）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipEligibilityLossListener 単体テスト（CMP-261203-1520・§1 トリガー）")
class MembershipEligibilityLossListenerTest {

    @Mock private MembershipEligibilityLossService eligibilityLossService;

    @InjectMocks
    private MembershipEligibilityLossListener listener;

    @Test
    @DisplayName("(a) 所属終了（退会・除名・unfollow）は受益者の全契約を再判定する")
    void 所属終了は受益者を再判定する() {
        listener.onMembershipEnded(new MembershipEndedEvent(11L, ScopeType.TEAM, 50L));

        verify(eligibilityLossService).reevaluateBeneficiary(11L);
    }

    @Test
    @DisplayName("(b) 所属の変更・削除（MEMBER→SUPPORTER 等）は受益者を再判定する。新規付与（ASSIGNED）は対象外")
    void 所属の変更は受益者を再判定する() {
        listener.onMembershipChanged(new MembershipChangedEvent(
                12L, "TEAM", 50L, MembershipChangedEvent.ChangeType.CHANGED));
        listener.onMembershipChanged(new MembershipChangedEvent(
                13L, "ORGANIZATION", 7L, MembershipChangedEvent.ChangeType.REMOVED));
        listener.onMembershipChanged(new MembershipChangedEvent(
                14L, "TEAM", 50L, MembershipChangedEvent.ChangeType.ASSIGNED));

        verify(eligibilityLossService).reevaluateBeneficiary(12L);
        verify(eligibilityLossService).reevaluateBeneficiary(13L);
        verify(eligibilityLossService, never()).reevaluateBeneficiary(14L);
    }

    @Test
    @DisplayName("(c) チーム削除・アーカイブ・組織削除はそのスコープの全契約を再判定する")
    void スコープの削除とアーカイブはスコープ全体を再判定する() {
        listener.onTeamDeleted(new TeamDeletedEvent(1L, 50L));
        listener.onTeamArchived(new TeamArchivedEvent(51L));
        listener.onOrganizationDeleted(new OrganizationDeletedEvent(1L, 7L));
        listener.onOrganizationArchived(new OrganizationArchivedEvent(null, 8L));

        verify(eligibilityLossService).reevaluateScope(ScopeKind.TEAM, 50L);
        verify(eligibilityLossService).reevaluateScope(ScopeKind.TEAM, 51L);
        verify(eligibilityLossService).reevaluateScope(ScopeKind.ORG, 7L);
        verify(eligibilityLossService).reevaluateScope(ScopeKind.ORG, 8L);
    }

    @Test
    @DisplayName("(d) 会員のみ設定の切替はスコープ全体を再判定する")
    void 設定の切替はスコープ全体を再判定する() {
        listener.onScopeChanged(new MembershipEligibilityScopeChangedEvent(ScopeKind.ORG, 7L));

        verify(eligibilityLossService).reevaluateScope(ScopeKind.ORG, 7L);
        verifyNoInteractionsForBeneficiary();
    }

    private void verifyNoInteractionsForBeneficiary() {
        verify(eligibilityLossService, never()).reevaluateBeneficiary(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("再判定の失敗は非同期リスナーの外へ伝播しない（取りこぼしは日次バッチが拾う）")
    void 再判定の失敗は伝播しない() {
        willThrow(new IllegalStateException("障害")).given(eligibilityLossService).reevaluateBeneficiary(11L);
        willThrow(new IllegalStateException("障害")).given(eligibilityLossService)
                .reevaluateScope(ScopeKind.TEAM, 50L);

        assertThatCode(() -> listener.onMembershipEnded(new MembershipEndedEvent(11L, ScopeType.TEAM, 50L)))
                .doesNotThrowAnyException();
        assertThatCode(() -> listener.onTeamDeleted(new TeamDeletedEvent(1L, 50L)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("契約: すべてのハンドラが AFTER_COMMIT・event-pool・BackgroundFeaturePolicy(ALWAYS) を宣言する")
    void 全ハンドラがコミット後に非同期で発火する() {
        List<Class<?>> eventTypes = List.of(
                MembershipEndedEvent.class, MembershipChangedEvent.class, TeamDeletedEvent.class,
                OrganizationDeletedEvent.class, OrganizationArchivedEvent.class, TeamArchivedEvent.class,
                MembershipEligibilityScopeChangedEvent.class);
        long handlers = 0;
        for (Method method : MembershipEligibilityLossListener.class.getDeclaredMethods()) {
            if (method.isSynthetic() || method.getParameterCount() != 1 || !eventTypes.contains(method.getParameterTypes()[0])) {
                continue;
            }
            handlers++;
            TransactionalEventListener tel = method.getAnnotation(TransactionalEventListener.class);
            assertThat(tel).as("%s に @TransactionalEventListener がある", method.getName()).isNotNull();
            assertThat(tel.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
            Async async = method.getAnnotation(Async.class);
            assertThat(async).as("%s に @Async がある", method.getName()).isNotNull();
            assertThat(async.value()).isEqualTo("event-pool");
            BackgroundFeaturePolicy policy = method.getAnnotation(BackgroundFeaturePolicy.class);
            assertThat(policy).as("%s に @BackgroundFeaturePolicy がある", method.getName()).isNotNull();
            // 課金を止める方向の処理は、決済の閉栓中でも実行する（取りこぼすと退会者への課金が続く）。
            assertThat(policy.mode()).isEqualTo(BackgroundFeatureMode.ALWAYS);
        }
        assertThat(handlers).as("購読するイベントの種類").isEqualTo(7);
    }

    @Test
    @DisplayName("CMP-261124-0159: 一括退出は 1 件のタスクで外した人をまとめて見直す（件数の上限判定はサービスが行う）")
    void 一括退出は1件のタスクで見直す() {
        listener.onMembershipsBulkEnded(new com.mannschaft.app.membership.event.MembershipsBulkEndedEvent("TEAM", 50L,
                java.util.List.of(new com.mannschaft.app.membership.event.MembershipsBulkEndedEvent.EndedMembership(21L, 101L),
                        new com.mannschaft.app.membership.event.MembershipsBulkEndedEvent.EndedMembership(22L, 102L),
                        new com.mannschaft.app.membership.event.MembershipsBulkEndedEvent.EndedMembership(21L, 103L)),
                com.mannschaft.app.membership.event.MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));

        verify(eligibilityLossService).reevaluateBeneficiaries(List.of(21L, 22L, 21L));
        verifyNoInteractionsForBeneficiary();
    }

    @Test
    @DisplayName("CMP-261124-0159: 1 件ずつ再発行されたイベントは condition で投入前に除く（@Async は本体の前に投入するため）")
    void 再発行は投入前に除く() throws Exception {
        assertThat(MembershipEligibilityLossListener.class
                .getDeclaredMethod("onMembershipEnded", MembershipEndedEvent.class)
                .getAnnotation(TransactionalEventListener.class).condition()).isEqualTo("!#event.bulkReplay()");
        assertThat(MembershipEligibilityLossListener.class
                .getDeclaredMethod("onMembershipChanged", MembershipChangedEvent.class)
                .getAnnotation(TransactionalEventListener.class).condition())
                .isEqualTo("!#event.appliedInIssuingTransaction()");
    }
}
