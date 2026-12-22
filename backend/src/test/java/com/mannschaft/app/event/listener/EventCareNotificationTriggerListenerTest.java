package com.mannschaft.app.event.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;

import com.mannschaft.app.event.event.EventCareNotificationTriggerEvent;
import com.mannschaft.app.event.event.EventCareNotificationTriggerEvent.Kind;
import com.mannschaft.app.family.service.CareEventNotificationService;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * {@link EventCareNotificationTriggerListener} ユニットテスト（Issue #2990 L5 / CMP-261002-1603）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EventCareNotificationTriggerListener ユニットテスト")
class EventCareNotificationTriggerListenerTest {

    private static final Long EVENT_ID = 700L;

    @Mock
    private CareEventNotificationService careEventNotificationService;

    @InjectMocks
    private EventCareNotificationTriggerListener listener;

    @Test
    @DisplayName("AFTER_COMMIT かつ event-pool の非同期リスナーである")
    void コミット後に非同期で発火する() throws Exception {
        Method m = EventCareNotificationTriggerListener.class.getMethod(
                "onEventCareNotificationTrigger", EventCareNotificationTriggerEvent.class);
        assertThat(m.getAnnotation(TransactionalEventListener.class).phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(m.getAnnotation(Async.class).value()).isEqualTo("event-pool");
    }

    @Test
    @DisplayName("CMP-261002-1603: NO_CONTACT_CHECK はケア対象者ごとに sendNoContactCheck を呼ぶ")
    void 不在確認はリスナーから送る() {
        listener.onEventCareNotificationTrigger(
                new EventCareNotificationTriggerEvent(EVENT_ID, Kind.NO_CONTACT_CHECK, List.of(1L, 2L)));

        verify(careEventNotificationService).sendNoContactCheck(1L, EVENT_ID);
        verify(careEventNotificationService).sendNoContactCheck(2L, EVENT_ID);
    }

    @Test
    @DisplayName("CMP-261002-1603: ABSENT_ALERT はケア対象者ごとに sendAbsentAlert を呼び、1人の失敗が他を巻き添えにしない")
    void 不在アラートは1人ずつ隔離して送る() {
        willThrow(new RuntimeException("模擬失敗")).given(careEventNotificationService).sendAbsentAlert(1L, EVENT_ID);

        assertThatCode(() -> listener.onEventCareNotificationTrigger(
                new EventCareNotificationTriggerEvent(EVENT_ID, Kind.ABSENT_ALERT, List.of(1L, 2L))))
                .doesNotThrowAnyException();

        verify(careEventNotificationService).sendAbsentAlert(2L, EVENT_ID);
    }

    @Test
    @DisplayName("RSVP_CONFIRMED / CHECKIN は従来どおり")
    void 従来の種別() {
        listener.onEventCareNotificationTrigger(
                new EventCareNotificationTriggerEvent(EVENT_ID, Kind.RSVP_CONFIRMED, List.of(1L)));
        listener.onEventCareNotificationTrigger(
                new EventCareNotificationTriggerEvent(EVENT_ID, Kind.CHECKIN, List.of(1L)));

        verify(careEventNotificationService).notifyRsvpConfirmed(1L, EVENT_ID);
        verify(careEventNotificationService).notifyCheckin(1L, EVENT_ID);
    }
}
