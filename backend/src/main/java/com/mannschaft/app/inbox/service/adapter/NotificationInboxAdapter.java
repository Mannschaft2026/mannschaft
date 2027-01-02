package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.inbox.InboxNotificationTypes;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.service.InboxDedupeKeyResolver;
import com.mannschaft.app.inbox.service.InboxItemContent;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.notification.dto.NotificationInboxItemView;
import com.mannschaft.app.notification.dto.NotificationInboxRowView;
import com.mannschaft.app.notification.service.NotificationInboxQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * F04.11 統合通知インボックス：NOTIFICATION ソースアダプタ（F04.3 notifications）。
 *
 * <p>本人に見える {@code notifications} を統一の形へ正規化する（読み取りのみ・書き込み越境なし＝CLAUDE.md 原則5）。
 * triage 状態/ラベルは集約サービスが被せる。設計書: 03_business_logic.md §2・§4。</p>
 *
 * <p><b>読み出し時の親チーム上限（CMP-261124-0159 PR-N・F00 §20.3.1）</b>: 通知は通知ドメインの読み取り窓口
 * {@link NotificationInboxQueryService} 経由で読む（Repository・Entity を直接読まない）。送り元が非公開チームで本人が
 * 正式メンバー以上でない通知は、通知一覧と同じ述語で受信箱にも出さない。</p>
 */
@Component
@RequiredArgsConstructor
public class NotificationInboxAdapter implements InboxSourceAdapter {

    private final NotificationInboxQueryService notificationInboxQueryService;
    private final InboxPriorityNormalizer priorityNormalizer;
    private final InboxDedupeKeyResolver dedupeKeyResolver;

    @Override
    public InboxSourceType sourceType() {
        return InboxSourceType.NOTIFICATION;
    }

    /** スヌーズ復帰 push（INBOX_SNOOZE_REVIVAL）は受信箱へ再流入させない（自己増殖の防止。ベル・通知一覧には出る）。 */
    @Override
    public InboxSourceRows fetchRows(Long userId, int maxItems) {
        return InboxSourceRows.of(notificationInboxQueryService.findInboxRows(
                userId, InboxNotificationTypes.INBOX_SNOOZE_REVIVAL, maxItems + 1), maxItems, this::toRow);
    }

    /** 行き先の補完（確認通知の受信者向け）は通知ドメインの窓口で済ませてある（D-1）。 */
    @Override
    public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
        return notificationInboxQueryService.findVisibleItems(userId, sourceIds).stream()
                .collect(Collectors.toMap(NotificationInboxItemView::id,
                        n -> new InboxItemContent(n.title(), n.body(), n.actionUrl())));
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        return notificationInboxQueryService.isVisibleTo(userId, sourceId);
    }

    @Override
    public Optional<String> canonicalRefOf(Long userId, Long sourceId) {
        return notificationInboxQueryService.findVisibleItem(userId, sourceId)
                .map(n -> canonicalRef(n.id(), n.sourceType(), n.sourceId()));
    }

    private InboxItemRow toRow(NotificationInboxRowView n) {
        return new InboxItemRow(InboxSourceType.NOTIFICATION, n.id(),
                priorityNormalizer.normalize(InboxSourceType.NOTIFICATION, n.priority()), n.createdAt(), n.read(),
                n.scopeType(), n.scopeId(), canonicalRef(n.id(), n.sourceType(), n.sourceId()), n.hasActionUrl());
    }

    /** 名寄せ（Phase 3 ①）：通知の終端 sourceType + sourceId を正規化。不能なら自分自身キーで畳まない。 */
    private String canonicalRef(Long id, String sourceType, Long sourceId) {
        return dedupeKeyResolver.canonicalRefOrSelf(sourceType, sourceId,
                InboxSourceType.NOTIFICATION.name() + ":" + id);
    }
}
