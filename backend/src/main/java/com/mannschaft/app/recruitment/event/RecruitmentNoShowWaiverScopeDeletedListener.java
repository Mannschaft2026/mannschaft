package com.mannschaft.app.recruitment.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.organization.event.OrganizationDeletedEvent;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReasonRecovery;
import com.mannschaft.app.team.event.TeamDeletedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 操作スコープの明示削除がコミットされた後に、募集が保有する免除の理由を消去する。 */
@Component
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverScopeDeletedListener {

    private final RecruitmentNoShowWaiverReasonRecovery reasonRecovery;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "削除済みチームの免除理由を消去する必要は募集機能の稼働状態に依存しない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTeamDeleted(TeamDeletedEvent event) {
        reasonRecovery.recoverDeletedScope(RecruitmentScopeType.TEAM, event.getTeamId());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "削除済み組織の免除理由を消去する必要は募集機能の稼働状態に依存しない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrganizationDeleted(OrganizationDeletedEvent event) {
        reasonRecovery.recoverDeletedScope(RecruitmentScopeType.ORGANIZATION, event.getOrganizationId());
    }
}
