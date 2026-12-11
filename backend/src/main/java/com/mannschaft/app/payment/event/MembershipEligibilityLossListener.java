package com.mannschaft.app.payment.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.organization.event.OrganizationArchivedEvent;
import com.mannschaft.app.organization.event.OrganizationDeletedEvent;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.team.event.TeamArchivedEvent;
import com.mannschaft.app.team.event.TeamDeletedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * 受益者の適格喪失のきっかけを受けて、会費契約の再判定（期末解約の予約）を起動する（CMP-261203-1520）。
 *
 * <p>イベントは「再判定のきっかけ」にすぎず、判定そのものは {@link MembershipEligibilityLossService} が
 * 購入時と同じゲートで行う（ORG は配下チームの MEMBER でも適格なので、受益者の全契約を再判定する）。
 * 業務トランザクションの commit 後（{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で動く
 * （{@code WithdrawalStripeHandler} と同型・domain_db_design_principles §越境イベント）。</p>
 *
 * <ul>
 *   <li>{@link MembershipEndedEvent}（退会・除名・unfollow）・{@link MembershipChangedEvent}（CHANGED/REMOVED。
 *       MEMBER→SUPPORTER 等）→ 受益者の全契約</li>
 *   <li>{@link TeamDeletedEvent}・{@link OrganizationDeletedEvent}・{@link TeamArchivedEvent}・{@link OrganizationArchivedEvent}
 *       → そのスコープの全契約（スコープが失われたので所属が残っていても非適格）</li>
 *   <li>{@link MembershipEligibilityScopeChangedEvent}（「会員のみ」ON の切替）→ スコープ全体</li>
 * </ul>
 * <p>{@code TeamMemberRemovedEvent} は {@link MembershipEndedEvent} と重複するため購読しない。</p>
 *
 * <p>失敗は外へ伝播させず ERROR ログに残す。取りこぼしは日次整合バッチ
 * （{@code MembershipEligibilityReconcileBatchService}）が補う。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MembershipEligibilityLossListener {

    private final MembershipEligibilityLossService eligibilityLossService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    // 一括退出の再発行は onMembershipsBulkEnded が 1 件のタスクでまとめて見直す（CMP-261124-0159）。@Async はメソッド本体より前に
    // タスクを投入するので、本体の早期 return ではなく condition で投入前に除く（人数分の空タスクを event-pool に積まない）
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, condition = "!#event.bulkReplay()")
    public void onMembershipEnded(MembershipEndedEvent event) {
        run("所属終了", event.userId(), () -> eligibilityLossService.reevaluateBeneficiary(event.userId()));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    // 一括退出の再発行（appliedInIssuingTransaction）は投入前に除く（上と同じ。CMP-261124-0159）
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, condition = "!#event.appliedInIssuingTransaction()")
    public void onMembershipChanged(MembershipChangedEvent event) {
        // 新規付与（ASSIGNED）は適格が広がる方向のため対象外。
        if (event.changeType() == MembershipChangedEvent.ChangeType.ASSIGNED) {
            return;
        }
        run("所属変更", event.userId(), () -> eligibilityLossService.reevaluateBeneficiary(event.userId()));
    }

    /**
     * 非公開化の一括退出（CMP-261124-0159）: 外した人の受益者適格を 1 件の非同期タスクでまとめて見直す
     * （1 件ずつのイベントにすると最大 1,000 人ぶんのタスクが event-pool の待ち行列を溢れさせ、拒否された分が見直されない）。
     * 対象の契約が上限を超えるときは event-pool を長時間占有しないよう日次整合バッチへ委ねる（reevaluateScope と同じ）。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMembershipsBulkEnded(com.mannschaft.app.membership.event.MembershipsBulkEndedEvent event) {
        List<Long> userIds = event.ended().stream()
                .map(com.mannschaft.app.membership.event.MembershipsBulkEndedEvent.EndedMembership::userId).toList();
        run("一括退出", event.scopeId(), () -> eligibilityLossService.reevaluateBeneficiaries(userIds));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTeamDeleted(TeamDeletedEvent event) {
        run("チーム削除", event.getTeamId(), () -> eligibilityLossService.reevaluateScope(ScopeKind.TEAM, event.getTeamId()));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrganizationDeleted(OrganizationDeletedEvent event) {
        run("組織削除", event.getOrganizationId(),
                () -> eligibilityLossService.reevaluateScope(ScopeKind.ORG, event.getOrganizationId()));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrganizationArchived(OrganizationArchivedEvent event) {
        run("組織のアーカイブ", event.getOrganizationId(),
                () -> eligibilityLossService.reevaluateScope(ScopeKind.ORG, event.getOrganizationId()));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTeamArchived(TeamArchivedEvent event) {
        run("チームのアーカイブ", event.getTeamId(),
                () -> eligibilityLossService.reevaluateScope(ScopeKind.TEAM, event.getTeamId()));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "止めると所属を失った会員への継続課金が期末解約されないまま続く。課金を止める方向の処理で、取りこぼしは日次整合バッチが拾うが、決済の閉栓中に止めても得るものがない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onScopeChanged(MembershipEligibilityScopeChangedEvent event) {
        run("会員のみ設定の切替", event.scopeId(),
                () -> eligibilityLossService.reevaluateScope(event.scopeKind(), event.scopeId()));
    }

    /** 再判定を実行し、失敗は伝播させず ERROR ログに残す（日次バッチが補う）。 */
    private void run(String trigger, Long key, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.error("適格喪失の再判定に失敗しました（日次整合バッチが拾い直します） きっかけ={}, key={}", trigger, key, e);
        }
    }
}
