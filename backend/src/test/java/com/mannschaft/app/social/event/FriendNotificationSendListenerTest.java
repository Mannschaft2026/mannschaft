package com.mannschaft.app.social.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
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
 * CMP-261002-1603 — {@link FriendNotificationSendListener} のユニットテスト。
 *
 * <p>フレンドチーム通知の送信は、業務TX（権限・フレンド関係の検証と宛先の解決）の内側では
 * {@link FriendNotificationSendEvent} を publish するだけに留め、実配送は本リスナーが
 * {@code AFTER_COMMIT} の後に宛先ごとの {@link NotificationDeliveryRunner#sendOne} で行う。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FriendNotificationSendListener ユニットテスト")
class FriendNotificationSendListenerTest {

    @Mock
    private NotificationDeliveryRunner notificationDeliveryRunner;

    @InjectMocks
    private FriendNotificationSendListener listener;

    @Test
    @DisplayName("AFTER_COMMIT かつ event-pool の非同期リスナーである")
    void コミット後に非同期で発火する() throws Exception {
        Method m = FriendNotificationSendListener.class.getMethod(
                "onFriendNotificationSend", FriendNotificationSendEvent.class);
        TransactionalEventListener tel = m.getAnnotation(TransactionalEventListener.class);
        assertThat(tel).isNotNull();
        assertThat(tel.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        Async async = m.getAnnotation(Async.class);
        assertThat(async).isNotNull();
        assertThat(async.value()).isEqualTo("event-pool");
    }

    @Test
    @DisplayName("宛先ごとに Runner#sendOne を1件ずつ呼ぶ")
    void 宛先ごとに配送する() {
        NotificationDeliveryRequest a = request(100L);
        NotificationDeliveryRequest b = request(101L);
        given(notificationDeliveryRunner.sendOne(any())).willReturn(NotificationDeliveryResult.DELIVERED);

        listener.onFriendNotificationSend(new FriendNotificationSendEvent(10L, "frdl_x", List.of(a, b)));

        verify(notificationDeliveryRunner).sendOne(a);
        verify(notificationDeliveryRunner).sendOne(b);
    }

    @Test
    @DisplayName("一人の配送失敗が他の宛先を巻き添えにしない")
    void 一人の配送失敗が他を巻き添えにしない() {
        NotificationDeliveryRequest a = request(100L);
        NotificationDeliveryRequest b = request(101L);
        given(notificationDeliveryRunner.sendOne(a)).willThrow(new IllegalStateException("db down"));
        given(notificationDeliveryRunner.sendOne(b)).willReturn(NotificationDeliveryResult.VISIBILITY_DENIED);

        assertThatCode(() -> listener.onFriendNotificationSend(
                new FriendNotificationSendEvent(10L, "frdl_x", List.of(a, b))))
                .doesNotThrowAnyException();

        verify(notificationDeliveryRunner, times(2)).sendOne(any());
    }

    @Test
    @DisplayName("宛先が空なら何もしない")
    void 宛先が空なら何もしない() {
        listener.onFriendNotificationSend(new FriendNotificationSendEvent(10L, "frdl_x", List.of()));
        verify(notificationDeliveryRunner, never()).sendOne(any());
    }

    private static NotificationDeliveryRequest request(Long recipient) {
        return new NotificationDeliveryRequest(recipient, "FRIEND_ANNOUNCEMENT", NotificationPriority.NORMAL,
                "t", "b", "FRIEND_TEAM", 10L, NotificationScopeType.FRIEND_TEAM, 20L, null, 1L);
    }
}
