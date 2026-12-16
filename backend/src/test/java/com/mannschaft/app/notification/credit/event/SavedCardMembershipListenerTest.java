package com.mannschaft.app.notification.credit.event;

import com.mannschaft.app.notification.credit.repository.SavedCardRegistrationRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import static org.mockito.Mockito.*;

class SavedCardMembershipListenerTest {
    private static final Instant NOW = Instant.parse("2026-12-15T02:00:00Z");
    private final SavedCardRepository cards = mock(SavedCardRepository.class);
    private final SavedCardRegistrationRepository registrations = mock(SavedCardRegistrationRepository.class);
    private final SavedCardMembershipListener listener = new SavedCardMembershipListener(
            cards, registrations, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void 降格と除名は責任者カードを停止し管理者維持と他スコープは変更しない() {
        listener.onMembershipChanged(new MembershipChangedEvent(10L, "ORGANIZATION", 20L,
                MembershipChangedEvent.ChangeType.CHANGED, false, true));
        listener.onMembershipChanged(event("ORGANIZATION", MembershipChangedEvent.ChangeType.REMOVED));
        verify(cards, times(2)).revokeManagedCards(20L, 10L, NOW);
        verify(registrations, times(2)).cancelUnfinished(20L, 10L, NOW);
        listener.onMembershipChanged(event("ORGANIZATION", MembershipChangedEvent.ChangeType.CHANGED));
        listener.onMembershipChanged(event("ORGANIZATION", MembershipChangedEvent.ChangeType.ASSIGNED));
        listener.onMembershipChanged(event("TEAM", MembershipChangedEvent.ChangeType.REMOVED));
        verifyNoMoreInteractions(cards, registrations);
    }

    private MembershipChangedEvent event(String scope, MembershipChangedEvent.ChangeType type) {
        return new MembershipChangedEvent(10L, scope, 20L, type);
    }
}
