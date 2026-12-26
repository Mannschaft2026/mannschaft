package com.mannschaft.app.onboarding.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.onboarding.service.OnboardingProgressFacade;
import com.mannschaft.app.organization.event.OrganizationMemberAuditEvent;
import com.mannschaft.app.team.event.TeamMemberAuditEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * チーム・組織への加入を受けて、オンボーディングを自動で開始する。
 *
 * <p>加入の合流点（{@code MembershipService#join}・招待の受諾）がコミットのうえで発行する監査イベントの
 * {@code JOINED} を受ける。有効なテンプレートが無い・進捗が既にある・正式メンバーでない場合は何もしない
 * （{@link OnboardingProgressFacade#startForNewMember}）。それ以外の失敗は握りつぶさず、
 * 非同期の未捕捉例外として記録させる。</p>
 *
 * <p>他ドメイン（在籍・プロフィール）を読むため、ここではトランザクションを開かない。</p>
 */
@Component
@RequiredArgsConstructor
public class OnboardingAutoStartListener {

    private final OnboardingProgressFacade progressFacade;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。加入に伴うオンボーディングの自動開始で、止めている間に加入した人の進捗を後から作る手段が無い。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleTeamMember(TeamMemberAuditEvent event) {
        if (event.getSubType() == TeamMemberAuditEvent.SubType.JOINED) {
            progressFacade.startForNewMember(event.getTargetUserId(), "TEAM", event.getTeamId());
        }
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。加入に伴うオンボーディングの自動開始で、止めている間に加入した人の進捗を後から作る手段が無い。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleOrganizationMember(OrganizationMemberAuditEvent event) {
        if (event.getSubType() == OrganizationMemberAuditEvent.SubType.JOINED) {
            progressFacade.startForNewMember(event.getTargetUserId(), "ORGANIZATION", event.getOrganizationId());
        }
    }
}
