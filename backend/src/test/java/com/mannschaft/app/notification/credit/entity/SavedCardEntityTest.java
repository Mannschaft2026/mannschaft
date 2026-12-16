package com.mannschaft.app.notification.credit.entity;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;

class SavedCardEntityTest {
    @Test
    void 確認と停止をモデル経由で記録する() {
        var card = SavedCardEntity.organization(1L, 2L, "pm_example");
        var confirmedAt = Instant.parse("2026-12-15T01:00:00Z");
        assertThat(card.isUsable()).isFalse();
        card.confirm(SavedCardLifecycle.Evidence.CONTRACT, true, 3L, confirmedAt, "v1");
        assertThat(card.isUsable()).isTrue();
        assertThat(card.getConfirmedByUserId()).isEqualTo(3L);
        assertThat(card.getConfirmedAt()).isEqualTo(confirmedAt);
        assertThat(card.getEvidence()).isEqualTo(SavedCardLifecycle.Evidence.CONTRACT);
        assertThat(card.getConsentVersion()).isEqualTo("v1");
        card.revoke(Instant.parse("2026-12-15T02:00:00Z"));
        assertThat(card.isUsable()).isFalse();
        assertThatThrownBy(() -> card.confirm(SavedCardLifecycle.Evidence.PORTAL, true, 3L, confirmedAt, "v1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 確認記録が不足すれば状態は変わらない() {
        var card = SavedCardEntity.organization(1L, 2L, "pm_example");
        assertThatThrownBy(() -> card.confirm(SavedCardLifecycle.Evidence.CONTRACT, true, null, Instant.parse("2026-12-15T01:00:00Z"), "v1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(card.isUsable()).isFalse();
    }
}
