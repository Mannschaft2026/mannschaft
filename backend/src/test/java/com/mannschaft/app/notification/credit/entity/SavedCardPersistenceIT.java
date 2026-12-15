package com.mannschaft.app.notification.credit.entity;

import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SavedCardPersistenceIT extends AbstractMySqlIntegrationTest {
    @Autowired private SavedCardRepository cards;
    @Autowired private EntityManager em;

    @Test
    @Transactional
    void 確認と停止を再取得し別組織からは取得できない() {
        var card = cards.saveAndFlush(SavedCardEntity.organization(101L, 102L, "pm_persistence_test"));
        var id = card.getId();
        em.clear();
        card = cards.findByIdAndOrganizationId(id, 101L).orElseThrow();
        assertThat(card.isUsable()).isFalse();
        card.confirm(SavedCardLifecycle.Evidence.PORTAL, true, 103L, Instant.parse("2026-12-15T01:00:00Z"), "v1");
        cards.flush();
        em.clear();
        card = cards.findByIdAndOrganizationId(id, 101L).orElseThrow();
        assertThat(card.isUsable()).isTrue();
        assertThat(card.getDelegated()).isTrue();
        assertThat(card.getEvidence()).isEqualTo(SavedCardLifecycle.Evidence.PORTAL);
        assertThat(cards.findByIdAndOrganizationId(id, 999L)).isEmpty();
        card.revoke(Instant.parse("2026-12-15T02:00:00Z"));
        cards.flush();
        em.clear();
        var revoked = cards.findByIdAndOrganizationId(id, 101L).orElseThrow();
        assertThat(revoked.isUsable()).isFalse();
        assertThatThrownBy(() -> revoked.confirm(SavedCardLifecycle.Evidence.CONTRACT, true, 103L, Instant.parse("2026-12-15T01:00:00Z"), "v1"))
                .isInstanceOf(IllegalStateException.class);
    }
}
