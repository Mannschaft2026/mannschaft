package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.notification.service.NotificationSnoozeService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/**
 * F04.11 統合通知インボックス：スヌーズの入口（CMP-261231-2120）。受信箱と通知一覧のどちらのスヌーズもここを通る。
 *
 * <p>受信箱で 1 枚に畳まれる相手（確認通知の受信者行・リマインドの通知など）も一緒にスヌーズし、時刻が来たときに知らせる
 * 通知が既読なら未読へ戻す。</p>
 *
 * <p><b>意図的に {@code @Transactional} を持たない</b>: 受信箱の行の書き込み（{@link InboxTriageService#snooze}）と通知の行の
 * 書き込み（{@link NotificationSnoozeService#markUnreadForSnooze}）は別ドメインなので、それぞれのトランザクションに閉じる（D-3T）。
 * 受信箱側が先に確定し、可視性・時刻の検証に落ちれば通知の行には触らない。</p>
 */
@Service
@RequiredArgsConstructor
public class InboxSnoozeService {

    private final InboxAggregationService aggregationService;
    private final InboxTriageService triageService;
    private final NotificationSnoozeService notificationSnoozeService;

    /** 1 件をスヌーズする。 */
    public InboxItemDto snooze(Long userId, InboxSourceType sourceType, Long sourceId, OffsetDateTime snoozedUntil) {
        InboxItemRef target = new InboxItemRef(sourceType, sourceId);
        List<InboxItemRef> companions =
                aggregationService.companionsOf(userId, aggregationService.buildFoldIndex(userId), target);
        return snooze(userId, target, companions, snoozedUntil).item();
    }

    /**
     * 畳まれる相手が分かっている 1 件をスヌーズする（一括操作が索引を使い回すときの入口）。
     *
     * @param companions 同じカードに畳まれる相手（{@link InboxAggregationService#companionsOf}）
     */
    InboxTriageService.SnoozeResult snooze(Long userId, InboxItemRef target, List<InboxItemRef> companions,
                                           OffsetDateTime snoozedUntil) {
        InboxTriageService.SnoozeResult result = triageService.snooze(userId, target.sourceType(), target.sourceId(),
                companions, notifierCandidates(userId, target, companions), snoozedUntil);
        if (result.notifier().sourceType() == InboxSourceType.NOTIFICATION) {
            notificationSnoozeService.markUnreadForSnooze(userId, result.notifier().sourceId());
        }
        return result;
    }

    /**
     * 対象の代わりに知らせてよい相手を選ぶ。確認通知の受信者行をスヌーズしたときだけ、受信者向けの通知に知らせさせる
     * （元の題名・行き先で知らせ、確認済みなら知らせないため。送信者を兼ねる人に届く未確認アラートは、確認しても既読に
     * ならないので選ばない）。通知は自分自身が、それ以外（メンション・お知らせ・TODO）は従来どおり対象自身が総称文で知らせる。
     */
    private List<InboxItemRef> notifierCandidates(Long userId, InboxItemRef target, List<InboxItemRef> companions) {
        if (target.sourceType() != InboxSourceType.CONFIRMABLE) {
            return List.of();
        }
        List<Long> notificationIds = companions.stream()
                .filter(ref -> ref.sourceType() == InboxSourceType.NOTIFICATION)
                .map(InboxItemRef::sourceId).toList();
        if (notificationIds.isEmpty()) {
            return List.of();
        }
        Set<Long> recipientNoticeIds = notificationSnoozeService.findConfirmableRecipientNoticeIds(userId, notificationIds);
        return companions.stream()
                .filter(ref -> ref.sourceType() == InboxSourceType.NOTIFICATION
                        && recipientNoticeIds.contains(ref.sourceId()))
                .toList();
    }
}
