package com.mannschaft.app.notification.service;

import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.dto.NotificationInboxItemView;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * 統合インボックス（F04.11）の NOTIFICATION ソース用の読み取り窓口（通知ドメイン）。
 *
 * <p>受信箱は本クラスの公開メソッド（通知の投影 {@link NotificationInboxItemView} と真偽値だけを返す）経由で通知を読む。
 * 通知一覧と同じく、送り元が非公開チームで本人が正式メンバー以上でない通知を出さない
 * （CMP-261124-0159 PR-N・F00 §20.3.1・AC-0159-39。判定は {@link NotificationTeamContentCap}＝共通の門の一括版 1 回）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationInboxQueryService {

    private final NotificationRepository notificationRepository;
    private final NotificationTeamContentCap notificationTeamContentCap;

    /**
     * 本人宛ての通知を、InboxPriority 相当の優先度順（URGENT→HIGH→NORMAL→LOW）→ 作成日時降順で最大 {@code window} 件返す
     * （{@code excludedType} の通知種別を除く。並びは従来の {@code findInboxByUserIdOrderByPriorityThenCreatedAtDesc} と同一）。
     *
     * @param userId       本人
     * @param excludedType 除外する通知種別（スヌーズ復帰 push）
     * @param window       最大件数（1 以上）
     * @return 本人に見える通知の投影
     */
    public List<NotificationInboxItemView> findInboxWindow(Long userId, String excludedType, int window) {
        Set<Long> hiddenTeamIds = notificationTeamContentCap.findHiddenTeamIds(userId);
        List<NotificationEntity> rows = hiddenTeamIds.isEmpty()
                ? notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                        userId, excludedType, PageRequest.of(0, window))
                : notificationRepository.findInboxByUserIdExcludingTeamsOrderByPriorityThenCreatedAtDesc(
                        userId, excludedType, hiddenTeamIds, PageRequest.of(0, window));
        return rows.stream().map(NotificationInboxQueryService::toView).toList();
    }

    /**
     * 本人宛てで、本人に見える通知か（他人宛・不在・親チーム上限で外した通知は false）。
     *
     * @param userId         本人
     * @param notificationId 通知 ID
     * @return 見えるなら true
     */
    public boolean isVisibleTo(Long userId, Long notificationId) {
        return notificationRepository.findByIdAndUserId(notificationId, userId)
                .filter(n -> !notificationTeamContentCap.isHidden(userId, n.getScopeType(), n.getScopeId()))
                .isPresent();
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
                n.getCreatedAt());
    }
}
