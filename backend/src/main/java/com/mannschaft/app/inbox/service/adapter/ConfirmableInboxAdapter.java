package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.service.InboxDedupeKeyResolver;
import com.mannschaft.app.inbox.service.InboxItemContent;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer.NormalizationContext;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.notification.confirmable.service.ConfirmableInboxQueryService;
import com.mannschaft.app.notification.confirmable.service.ConfirmableInboxQueryService.ConfirmableContent;
import com.mannschaft.app.notification.confirmable.service.ConfirmableInboxQueryService.ConfirmableRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * F04.11 統合通知インボックス：CONFIRMABLE ソースアダプタ（F04.9 confirmable_notification_recipients）。
 *
 * <p>本人宛て・未確認（{@code is_confirmed = false}）・未除外（{@code excluded_at IS NULL}）・親が ACTIVE
 * （CMP-261002-1602: 取り消し・期限切れ・完了は確認できないため出さない）の確認必須通知受信者を
 * 取得し、親 {@code confirmable_notification} から title/body/priority/deadline/actionUrl を写像して統一 DTO へ
 * 正規化する（読み取りのみ・書き込み越境なし＝CLAUDE.md 原則5）。priority は
 * {@link InboxPriorityNormalizer#normalizeConfirmable}（未確認かつ締切 24h 以内は URGENT に昇格・01 §3.2）。
 * sourceId は recipient.id（01 §3.2）、occurredAt は親 created_at。
 * 設計書: 03_business_logic.md §2/§7・04_security_operations.md §1.2。</p>
 *
 * <p><b>確認状態の正本は F04.9</b>: インボックスの archive/snooze は確認状態と独立（設計書 §7）。
 * 本アダプタはあくまで未確認の保留中通知を「仕分け対象」として読み出すだけで、確認状態は書き換えない。</p>
 */
@Component
@RequiredArgsConstructor
public class ConfirmableInboxAdapter implements InboxSourceAdapter {

    private final ConfirmableInboxQueryService confirmableInboxQueryService;
    private final InboxPriorityNormalizer priorityNormalizer;

    @Override
    public InboxSourceType sourceType() {
        return InboxSourceType.CONFIRMABLE;
    }

    @Override
    public InboxSourceRows fetchRows(Long userId, int maxItems) {
        NormalizationContext ctx = currentContext();
        return InboxSourceRows.of(confirmableInboxQueryService.findRows(userId, maxItems + 1), maxItems,
                r -> toRow(r, ctx));
    }

    @Override
    public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
        return confirmableInboxQueryService.findContents(userId, sourceIds).stream()
                .collect(Collectors.toMap(ConfirmableContent::recipientId,
                        r -> new InboxItemContent(r.title(), r.body(), r.actionUrl())));
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        return confirmableInboxQueryService.isVisibleTo(userId, sourceId);
    }

    /**
     * 名寄せ（Phase 3 ①・CMP-261002-1602）：配信で同じ人に届く通知テーブルの行
     * （source_type=CONFIRMABLE_NOTIFICATION・source_id=親id）と 1 枚に畳むため、親 id のキーにする。
     * sourceId は受信者行のまま（トリアージ状態・IDOR 判定の鍵は変えない）。未確認のものだけを読むので常に未読。
     * 行き先は、関連ページが無ければ受信者本人の確認画面で必ず補われる。
     */
    private InboxItemRow toRow(ConfirmableRow r, NormalizationContext ctx) {
        LocalDateTime deadline = r.deadlineAt() != null
                ? LocalDateTime.ofInstant(r.deadlineAt(), ZoneOffset.UTC) : null;
        return new InboxItemRow(InboxSourceType.CONFIRMABLE, r.recipientId(),
                priorityNormalizer.normalizeConfirmable(r.priority(), deadline, false, ctx), r.createdAt(), false,
                r.scopeType(), r.scopeId(),
                InboxDedupeKeyResolver.confirmableNotificationKey(r.notificationId()), true);
    }

    /** 現在のユーザー TZ で正規化コンテキストを構築する（未セット時は UTC）。 */
    private NormalizationContext currentContext() {
        ZoneId zone = TimezoneContextHolder.get();
        return new NormalizationContext(LocalDateTime.now(), zone);
    }
}
