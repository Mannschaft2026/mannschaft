package com.mannschaft.app.notification.credit.entity;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SavedCardLifecycleTest {
    @Test
    void 法人カードは委任と根拠の確認後だけ利用でき停止後は復活しない() {
        var card = SavedCardLifecycle.organization();
        assertThat(card.isUsable()).isFalse();
        assertThatThrownBy(() -> card.confirm(null, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> card.confirm(SavedCardLifecycle.Evidence.CONTRACT, false)).isInstanceOf(IllegalArgumentException.class);
        card.confirm(SavedCardLifecycle.Evidence.PORTAL, true);
        assertThat(card.isUsable()).isTrue();
        card.revoke();
        assertThat(card.isUsable()).isFalse();
        assertThatThrownBy(() -> card.confirm(SavedCardLifecycle.Evidence.CONTRACT, true)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 個人紐付けは責任者を要し停止後は利用できない() {
        assertThatThrownBy(() -> SavedCardLifecycle.managedBy(null)).isInstanceOf(IllegalArgumentException.class);
        var card = SavedCardLifecycle.managedBy(42L);
        assertThat(card.ownerId()).isEqualTo(42L);
        assertThat(card.isUsable()).isTrue();
        assertThatThrownBy(() -> card.confirm(SavedCardLifecycle.Evidence.CONTRACT, true)).isInstanceOf(IllegalStateException.class);
        card.revoke();
        assertThat(card.isUsable()).isFalse();
    }
}
