package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * F04.9 確認通知: 確認したとき、本人宛ての通知テーブルの行を既読にするリスナー（CMP-261002-1602 AC1-3）。
 *
 * <p>配信（{@code ConfirmableFanoutChunkSink}）・同期送信・リマインドは、受信者ごとに
 * {@code source_type=CONFIRMABLE_NOTIFICATION}・{@code source_id=親id} の通知の行を作る。確認しても
 * その行が未読のまま残ると、統合インボックス（F04.11）で同じ確認通知のカードが UNREAD のまま残る。
 * そこで {@link ConfirmableNotificationConfirmedEvent}（アプリ内の確認・トークン URL の確認の両方で発行）を受け、
 * 本人の該当行をまとめて既読にする。</p>
 *
 * <p><b>トランザクション境界</b>: notifications は確認通知と同じ notification ドメインなので越境ではない。
 * 素の {@link EventListener} は publish した確認のトランザクションの中で同期に走るため、確認と既読化は
 * 原子的にコミット・ロールバックされる（確認が巻き戻れば既読化も巻き戻る）。通知を作る処理ではない
 * （既読化のみ）ので、付随通知の AFTER_COMMIT 規約（原則5）の対象外。</p>
 *
 * <p>送信者向けの未確認アラート（{@code CONFIRMABLE_NOTIFICATION_SENDER_ALERT}）は送信者への別の知らせなので
 * 既読にしない（本人が送信者を兼ねる場合の境界）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConfirmableNotificationConfirmedReadListener {

    /** 配信・リマインドで受信者へ作る通知の行のソース種別（ConfirmableFanoutChunkSink 等と同じ値）。 */
    public static final String SOURCE_TYPE = "CONFIRMABLE_NOTIFICATION";

    /**
     * 確認したら既読にする、受信者宛ての通知の種別（配信・同期送信・ペナルティ適用の同期送信・
     * 手動リマインド・自動リマインド 1/2 回目）。
     */
    public static final List<String> RECIPIENT_NOTIFICATION_TYPES = List.of(
            "CONFIRMABLE_NOTIFICATION",
            "RECRUITMENT_PENALTY_APPLIED",
            "CONFIRMABLE_NOTIFICATION_REMINDER",
            "CONFIRMABLE_NOTIFICATION_REMINDER_1",
            "CONFIRMABLE_NOTIFICATION_REMINDER_2");

    private final NotificationRepository notificationRepository;

    /**
     * 確認した本人宛ての、同じ確認通知の通知の行を既読にする。
     *
     * @param event 確認通知確認済みイベント
     */
    @EventListener
    public void onConfirmed(ConfirmableNotificationConfirmedEvent event) {
        int read = notificationRepository.markAsReadByUserIdAndSource(
                event.getUserId(), SOURCE_TYPE, event.getConfirmableNotificationId(),
                RECIPIENT_NOTIFICATION_TYPES);
        log.debug("確認通知の通知行を既読化: notificationId={}, userId={}, count={}",
                event.getConfirmableNotificationId(), event.getUserId(), read);
    }
}
