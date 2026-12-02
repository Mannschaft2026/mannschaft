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
 * F04.9 確認通知: 取り消し・期限切れになったとき、全受信者のベルの通知の行を既読にするリスナー
 * （CMP-261002-1602 マスター裁定）。
 *
 * <p>取り消し・期限切れの確認通知はもう確認できないので、配信・リマインドで受信者ごとに作った
 * {@code source_type=CONFIRMABLE_NOTIFICATION}・{@code source_id=親id} の通知の行が未読のまま残ると、
 * 統合インボックス（F04.11）とベルに対応できない未読が残り続ける。そこで
 * {@link ConfirmableNotificationClosedEvent} を受け、全受信者の該当行（受信者向けの種別
 * {@link ConfirmableNotificationLinks#RECIPIENT_NOTIFICATION_TYPES}）をまとめて既読にする。</p>
 *
 * <p><b>トランザクション境界</b>: 確認時の既読化（{@link ConfirmableNotificationConfirmedReadListener}）と同じく、
 * notifications は確認通知と同じ notification ドメインなので越境ではない。素の {@link EventListener} は
 * 状態を変えたトランザクションの中で同期に走るため、取り消し・期限切れと既読化は原子的にコミット・ロールバック
 * される。通知を作る処理ではない（既読化のみ）ので、付随通知の AFTER_COMMIT 規約の対象外。</p>
 *
 * <p>送信者向けの未確認アラート（{@code CONFIRMABLE_NOTIFICATION_SENDER_ALERT}）は送信者への別の知らせなので既読にしない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConfirmableNotificationClosedReadListener {

    private final NotificationRepository notificationRepository;

    /**
     * 閉じた確認通知の、全受信者宛ての通知の行を既読にする。
     *
     * @param event 確認通知が閉じたイベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。取り消し・期限切れと同じトランザクションで同期に走る既読化で、止めるともう確認できない確認通知のベルの通知が未読のまま残り、イベントは再生されない")
    @EventListener
    public void onClosed(ConfirmableNotificationClosedEvent event) {
        int read = notificationRepository.markAsReadBySource(
                ConfirmableNotificationLinks.APP_NOTIFICATION_SOURCE_TYPE,
                event.getConfirmableNotificationId(), ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES);
        log.debug("閉じた確認通知の通知行を既読化: notificationId={}, status={}, count={}",
                event.getConfirmableNotificationId(), event.getStatus(), read);
    }
}
