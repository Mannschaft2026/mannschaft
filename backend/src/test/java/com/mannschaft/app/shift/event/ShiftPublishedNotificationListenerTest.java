package com.mannschaft.app.shift.event;

import com.mannschaft.app.notification.fanout.NotificationFanoutJobService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

/** {@link ShiftPublishedNotificationListener} の遷移先（CMP-261203-1210）。全員向けなので /my/shift を指す。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftPublishedNotificationListener 単体テスト")
class ShiftPublishedNotificationListenerTest {

    @Mock private NotificationFanoutJobService fanoutJobService;

    @InjectMocks
    private ShiftPublishedNotificationListener listener;

    @Test
    @DisplayName("公開通知の actionUrl は FE に実在する /my/shift（SUPPORTER でも 403 にならない）")
    void actionUrlは自分のシフト() {
        listener.onShiftPublished(new ShiftPublishedEvent(7L, 3L, 9L, LocalDateTime.of(2026, 12, 1, 9, 0)));

        ArgumentCaptor<String> actionUrl = ArgumentCaptor.forClass(String.class);
        verify(fanoutJobService).enqueue(anyString(), anyString(), eq("SHIFT_PUBLISHED"), any(), any(), any(),
                any(), any(), eq("SHIFT_SCHEDULE"), eq(7L), actionUrl.capture(), anyLong());
        assertThat(actionUrl.getValue()).isEqualTo("/my/shift");
    }
}
