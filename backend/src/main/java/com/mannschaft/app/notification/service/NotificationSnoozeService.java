package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 通知のスヌーズのうち、通知の行に触る部分の窓口（通知ドメイン。CMP-261231-2120）。
 *
 * <p>スヌーズの状態は受信箱（F04.11）の {@code inbox_item_states} が正本で、受信箱は本クラスの公開メソッド
 * （ID と真偽値だけをやり取りする）経由で通知を扱う（通知の実体・Repository を直接触らない）。</p>
 */
@Service
@RequiredArgsConstructor
public class NotificationSnoozeService {

    private final NotificationRepository notificationRepository;
    private final NotificationDispatchService notificationDispatchService;
    private final ExtendedScopeTypeGuard extendedScopeTypeGuard;

    /**
     * スヌーズした本人の通知が既読なら未読へ戻す。時刻が来たとき未読で一覧へ戻り、知らせの対象になる
     * （スヌーズ中に既読になったものと区別するため、既読のままにしない）。
     *
     * @param userId         本人
     * @param notificationId 通知 ID
     */
    @Transactional
    public void markUnreadForSnooze(Long userId, Long notificationId) {
        notificationRepository.markAsUnreadByIdAndUserId(notificationId, userId);
    }

    /**
     * 本人宛ての通知のうち、確認通知の受信者へ作られたもの（配信・リマインド）を選ぶ。送信者向けの未確認アラートは含めない。
     *
     * @param userId          本人
     * @param notificationIds 候補の通知 ID（空でないこと）
     * @return 受信者向けの通知 ID
     */
    public Set<Long> findConfirmableRecipientNoticeIds(Long userId, List<Long> notificationIds) {
        return new HashSet<>(notificationRepository.findIdsByUserIdAndIdInAndNotificationTypeIn(
                userId, notificationIds, ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES));
    }

    /**
     * スヌーズの時刻が来た通知を、元の題名・行き先のまま既存の配信経路（設定・閲覧可否・親チーム上限の判定つき）で送り直す。
     * 通知の行は増やさない。
     *
     * <p>送らないもの: 行が無い・本人に見えない、スヌーズ中に既読になった（確認・取り消し・期限切れなどで用が済んだ）、
     * 先行リリースの閉鎖中で範囲外スコープ（委員会）。</p>
     *
     * @param userId         本人
     * @param notificationId 通知 ID
     * @return 配信へ渡したら true
     */
    public boolean redeliverIfUnread(Long userId, Long notificationId) {
        Optional<NotificationEntity> target = notificationRepository.findByIdAndUserId(notificationId, userId)
                .filter(notification -> !notification.isAlreadyRead())
                .filter(this::isInOpenScope);
        target.ifPresent(notificationDispatchService::dispatch);
        return target.isPresent();
    }

    private boolean isInOpenScope(NotificationEntity notification) {
        return !extendedScopeTypeGuard.shouldExcludeOutOfScope()
                || notification.getScopeType() == null
                || !ExtendedScopeTypeGuard.isOutOfScopeType(notification.getScopeType().name());
    }
}
