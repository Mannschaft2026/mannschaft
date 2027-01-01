package com.mannschaft.app.notification.service;

import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.dto.NotificationInboxItemView;
import com.mannschaft.app.notification.dto.NotificationInboxRowView;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationInboxRowRepository;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 統合インボックス（F04.11）の NOTIFICATION ソース用の読み取り窓口（通知ドメイン）。
 *
 * <p>受信箱は本クラスの公開メソッド（通知の投影 {@link NotificationInboxItemView} と真偽値だけを返す）経由で通知を読む
 * （通知の実体・Repository を直接読まない）。送り元が非公開チームで本人が正式メンバー以上でない通知は、取得の SQL そのものが
 * 外す（{@link NotificationRepository#TEAM_CONTENT_CAP}。CMP-261124-0159 PR-N・F00 §20.3.1・AC-0159-39）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationInboxQueryService {

    private final NotificationRepository notificationRepository;
    private final NotificationInboxRowRepository inboxRowRepository;

    /**
     * 本人に見える通知すべての判定用の行（題名・本文は読まない）を、InboxPriority 相当の優先度順 → 新しい順に最大 {@code limit} 件返す
     * （{@code excludedType} の通知種別を除く。CMP-270101-0901）。
     *
     * @param userId       本人
     * @param excludedType 除外する通知種別（スヌーズ復帰 push）
     * @param limit        最大件数（1 以上）
     * @return 判定用の投影
     */
    public List<NotificationInboxRowView> findInboxRows(Long userId, String excludedType, int limit) {
        return inboxRowRepository.findRows(userId, excludedType, limit);
    }

    /**
     * 指定した通知のうち、本人に見えるものの投影（見えない・消えた通知は含めない。順序は保証しない）。
     *
     * @param userId          本人
     * @param notificationIds 通知 ID（1 件以上・1 ページ分）
     * @return 通知の投影
     */
    public List<NotificationInboxItemView> findVisibleItems(Long userId, Collection<Long> notificationIds) {
        return notificationRepository.findVisibleByUserIdAndIdIn(userId, notificationIds).stream()
                .map(NotificationInboxQueryService::toView).toList();
    }

    /**
     * 本人宛てで、本人に見える通知か（他人宛・不在・親チーム上限で外した通知は false）。
     *
     * @param userId         本人
     * @param notificationId 通知 ID
     * @return 見えるなら true
     */
    public boolean isVisibleTo(Long userId, Long notificationId) {
        return notificationRepository.findByIdAndUserId(notificationId, userId).isPresent();
    }

    /**
     * 本人宛てで、本人に見える通知 1 件の投影（見えなければ空）。
     *
     * @param userId         本人
     * @param notificationId 通知 ID
     * @return 通知の投影
     */
    public Optional<NotificationInboxItemView> findVisibleItem(Long userId, Long notificationId) {
        return notificationRepository.findByIdAndUserId(notificationId, userId)
                .map(NotificationInboxQueryService::toView);
    }

    private static NotificationInboxItemView toView(NotificationEntity n) {
        return new NotificationInboxItemView(
                n.getId(),
                n.getTitle(),
                n.getBody(),
                n.getPriority() != null ? n.getPriority().name() : null,
                n.isAlreadyRead(),
                n.getScopeType() != null ? n.getScopeType().name() : null,
                n.getScopeId(),
                n.getSourceType(),
                n.getSourceId(),
                ConfirmableNotificationLinks.inboxActionUrl(n),
                n.getCreatedAt() != null ? n.getCreatedAt().toInstant(java.time.ZoneOffset.UTC) : null);
    }
}
