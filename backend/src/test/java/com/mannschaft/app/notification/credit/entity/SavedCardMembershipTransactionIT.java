package com.mannschaft.app.notification.credit.entity;

import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SavedCardMembershipTransactionIT extends AbstractMySqlIntegrationTest {
    @Autowired private SavedCardRepository cards;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private TransactionTemplate tx;

    @Test
    void 除名と同じトランザクションで停止しロールバックも連動する() {
        var ids = tx.execute(status -> {
            var managed = cards.save(SavedCardEntity.managedBy(3001L, 3002L, "pm_tx_managed", 3003L));
            var organization = cards.save(SavedCardEntity.organization(3001L, 3002L, "pm_tx_organization"));
            organization.confirm(SavedCardLifecycle.Evidence.CONTRACT, true, 3002L, java.time.LocalDateTime.now(), "v1");
            cards.flush();
            return java.util.List.of(managed.getId(), organization.getId());
        });
        try {
            tx.executeWithoutResult(status -> {
                events.publishEvent(new MembershipChangedEvent(3003L, "ORGANIZATION", 3001L, MembershipChangedEvent.ChangeType.REMOVED));
                status.setRollbackOnly();
            });
            assertThat(cards.findById(ids.get(0)).orElseThrow().isUsable()).isTrue();
            tx.executeWithoutResult(status -> events.publishEvent(new MembershipChangedEvent(3003L, "ORGANIZATION", 3001L, MembershipChangedEvent.ChangeType.REMOVED)));
            assertThat(cards.findById(ids.get(0)).orElseThrow().isUsable()).isFalse();
            assertThat(cards.findById(ids.get(1)).orElseThrow().isUsable()).isTrue();
        } finally {
            tx.executeWithoutResult(status -> cards.deleteAllById(ids));
        }
    }
}
