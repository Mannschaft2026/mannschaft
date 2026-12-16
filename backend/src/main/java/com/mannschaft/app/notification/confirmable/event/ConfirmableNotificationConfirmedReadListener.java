package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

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

    private final NotificationRepository notificationRepository;

    /**
     * 確認した本人宛ての、同じ確認通知の通知の行を既読にする。
     *
     * @param event 確認通知確認済みイベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。確認と同じトランザクションで同期に走る既読化で、止めると確認済みの確認通知のベルの通知が未読のまま残り、イベントは再生されない")
    @EventListener
    public void onConfirmed(ConfirmableNotificationConfirmedEvent event) {
        int read = notificationRepository.markAsReadByUserIdAndSource(
                event.getUserId(), ConfirmableNotificationLinks.APP_NOTIFICATION_SOURCE_TYPE,
                event.getConfirmableNotificationId(), ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES);
        log.debug("確認通知の通知行を既読化: notificationId={}, userId={}, count={}",
                event.getConfirmableNotificationId(), event.getUserId(), read);
    }
}
