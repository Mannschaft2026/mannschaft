package com.mannschaft.app.notification.credit.event;

import com.mannschaft.app.auth.event.UserAnonymizedEvent;
import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 通常の所属終了・管理者降格と同じトランザクションで個人紐付けカードを停止する。 */
@Component
@RequiredArgsConstructor
public class SavedCardMembershipListener {
    private final SavedCardRepository cards;
    private final Clock clock;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "管理者資格を失ったカードの利用を停止するため常時実行する")
    @EventListener(condition = "#event.scopeType().equalsIgnoreCase('ORGANIZATION') && #event.changeType().name() != 'ASSIGNED' && !#event.appliedInIssuingTransaction()")
    @Transactional(propagation = Propagation.MANDATORY)
    public void onMembershipChanged(MembershipChangedEvent event) {
        if (!"ORGANIZATION".equalsIgnoreCase(event.scopeType()) || event.appliedInIssuingTransaction()
                || event.changeType() == MembershipChangedEvent.ChangeType.ASSIGNED) {
            return;
        }
        if (event.changeType() == MembershipChangedEvent.ChangeType.REMOVED
                || event.organizationAdminRevoked()) {
            cards.revokeManagedCards(event.scopeId(), event.userId(), clock.instant());
        }
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "退会申請と同時に全組織の名義人カードを利用停止するため")
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onWithdrawalRequested(WithdrawalRequestedEvent event) {
        cards.revokeAllManagedCards(event.getUserId(), clock.instant());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "即時退会と同時に全組織の名義人カードを利用停止するため")
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onUserAnonymized(UserAnonymizedEvent event) {
        cards.revokeAllManagedCards(event.getUserId(), clock.instant());
    }
}
