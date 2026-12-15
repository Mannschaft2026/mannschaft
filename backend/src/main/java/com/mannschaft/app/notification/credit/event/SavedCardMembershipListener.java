package com.mannschaft.app.notification.credit.event;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.credit.repository.SavedCardRegistrationRepository;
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
    private final AccessControlService access;
    private final SavedCardRepository cards;
    private final SavedCardRegistrationRepository registrations;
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
                || !access.isAdmin(event.userId(), event.scopeId(), "ORGANIZATION")) {
            var now = clock.instant();
            registrations.cancelUnfinished(event.scopeId(), event.userId(), now);
            cards.revokeManagedCards(event.scopeId(), event.userId(), now);
        }
    }
}
