package com.mannschaft.app.notification.credit.entity;

import com.mannschaft.app.notification.credit.repository.SavedCardRegistrationRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SavedCardPersistenceIT extends AbstractMySqlIntegrationTest {
    @Autowired private SavedCardRepository cards;
    @Autowired private SavedCardRegistrationRepository registrations;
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

    @Test
    @Transactional
    void Stripe支払手段は同じ大文字小文字の参照だけで検索と重複判定をする() {
        String suffix = "1".repeat(196);
        String paymentMethodId = "pm_A" + suffix;
        String otherPaymentMethodId = "pm_a" + suffix;
        var original = cards.saveAndFlush(SavedCardEntity.organization(101L, 102L, paymentMethodId));
        em.clear();

        assertThat(cards.findById(original.getId()).orElseThrow().getStripePaymentMethodId())
                .isEqualTo(paymentMethodId);
        assertThat(cards.existsByStripePaymentMethodId(paymentMethodId)).isTrue();
        assertThat(cards.existsByStripePaymentMethodId(otherPaymentMethodId)).isFalse();
        cards.saveAndFlush(SavedCardEntity.organization(101L, 102L, otherPaymentMethodId));
        assertThat(cards.existsByStripePaymentMethodId(otherPaymentMethodId)).isTrue();
        assertThatThrownBy(() -> cards.saveAndFlush(SavedCardEntity.organization(101L, 102L, paymentMethodId)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Transactional
    void Stripe登録参照はNULLと大文字小文字を保って再取得できる() {
        var first = registrations.saveAndFlush(newRegistration("cus_Persistence"));
        var second = registrations.saveAndFlush(newRegistration("cus_persistence"));
        em.clear();
        first = registrations.findById(first.getId()).orElseThrow();
        second = registrations.findById(second.getId()).orElseThrow();
        assertThat(first.getStripeSetupId()).isNull();
        assertThat(second.getStripeSetupId()).isNull();

        first.recordSetup("seti_Persistence");
        second.recordSetup("seti_persistence");
        registrations.flush();
        em.clear();
        var upper = registrations.findById(first.getId()).orElseThrow();
        var lower = registrations.findById(second.getId()).orElseThrow();
        assertThat(upper.getStripeCustomerId()).isEqualTo("cus_Persistence");
        assertThat(upper.getStripeSetupId()).isEqualTo("seti_Persistence");
        assertThat(lower.getStripeCustomerId()).isEqualTo("cus_persistence");
        assertThat(lower.getStripeSetupId()).isEqualTo("seti_persistence");

        var duplicate = newRegistration("cus_persistence");
        duplicate.recordSetup("seti_Persistence");
        assertThatThrownBy(() -> registrations.saveAndFlush(duplicate))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static SavedCardRegistrationEntity newRegistration(String customerId) {
        return SavedCardRegistrationEntity.start(101L, 102L, SavedCardLifecycle.Ownership.MANAGER,
                "v1", customerId, Instant.parse("2026-12-15T02:00:00Z"));
    }
}
