package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.inbox.InboxNotificationTypes;
import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.service.InboxDedupeKeyResolver;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.dto.NotificationInboxItemView;
import com.mannschaft.app.notification.service.NotificationInboxQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * F04.11 統合通知インボックス：NOTIFICATION ソースアダプタ（F04.3 notifications）。
 *
 * <p>{@code notifications} を本人宛て・<b>InboxPriority 相当の優先度順（URGENT→HIGH→NORMAL→LOW）→
 * 作成日時降順</b>で境界付きウィンドウ取得し、統一 DTO へ正規化する
 * （読み取りのみ・書き込み越境なし＝CLAUDE.md 原則5）。triage 状態/ラベルは集約サービスが被せる。
 * 設計書: 03_business_logic.md §2・§4.1。</p>
 *
 * <p><b>取りこぼし根治（Phase3 ③）</b>: 取得順を集約サービスのグローバル全順序（priority 第一）に
 * 一致させるため、created_at 降順のみの旧クエリではなく
 * {@code findInboxByUserIdOrderByPriorityThenCreatedAtDesc}（priority 第一順）を使う。これにより
 * 「古いが高 priority の通知」が window 外へ脱落する欠落を根絶する。</p>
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

    @Override
    public List<InboxItemDto> fetch(Long userId, int window) {
        if (window <= 0) {
            return List.of();
        }
        // F04.11 Phase3 ②：スヌーズ復帰 push（INBOX_SNOOZE_REVIVAL）はインボックス受信箱に
        // 再流入させない（自己増殖の防止）。ベル/通知一覧には出るが、ここでは除外する。
        // Phase3 ③：境界付きウィンドウ＝ window 件まで（無制限 fetch を根絶）。さらに取得順を
        // priority 第一（URGENT→HIGH→NORMAL→LOW）→ created_at 降順にし、集約のグローバル全順序と
        // 一致させる。これで「古いが高 priority」の通知が window 外へ脱落する取りこぼしを根絶する。
        return notificationInboxQueryService
                .findInboxWindow(userId, InboxNotificationTypes.INBOX_SNOOZE_REVIVAL, window)
                .stream()
                .map(this::toDto)
                .toList();
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        return notificationInboxQueryService.isVisibleTo(userId, sourceId);
    }

    @Override
    public Optional<String> canonicalRefOf(Long userId, Long sourceId) {
        return notificationInboxQueryService.findVisibleItem(userId, sourceId).map(this::toDto)
                .map(InboxItemDto::canonicalRef);
    }

    /**
     * 行き先 URL。確認通知の配信で作られる行（{@code source_type=CONFIRMABLE_NOTIFICATION}）で actionUrl が空なら、
     * 受信者本人の確認画面（{@link ConfirmableNotificationLinks#receiverPath}）で補う（CMP-261002-1602。
     * 行き先の無いカードにしない）。補うのは受信者向けの通知種別
     * （{@link ConfirmableNotificationLinks#RECIPIENT_NOTIFICATION_TYPES}）だけで、送信者向けの未確認アラート
     * （{@code CONFIRMABLE_NOTIFICATION_SENDER_ALERT}）は補わない（送信者は受信者ではないため確認画面が 404 になる）。
     * それ以外の通知は手を加えない。
     */
    static String resolveActionUrl(String actionUrl, String sourceType, Long sourceId, String notificationType) {
        return ConfirmableNotificationLinks.inboxActionUrl(actionUrl, sourceType, sourceId, notificationType);
    }

    private InboxItemDto toDto(NotificationInboxItemView n) {
        InboxPriority priority = priorityNormalizer.normalize(InboxSourceType.NOTIFICATION, n.priority());

        InboxState sourceState = n.read() ? InboxState.READ : InboxState.UNREAD;

        InboxItemDto.ScopeDto scope = new InboxItemDto.ScopeDto(n.scopeType(), n.scopeId(), null);

        // 名寄せ（Phase 3 ①）：通知の終端 sourceType + sourceId を正規化。不能なら自分自身キーで畳まない。
        String selfKey = InboxSourceType.NOTIFICATION.name() + ":" + n.id();
        String canonicalRef = dedupeKeyResolver.canonicalRefOrSelf(n.sourceType(), n.sourceId(), selfKey);
        // 行き先の補完（確認通知の受信者向け）は通知ドメインの窓口で済ませてある（D-1）。

        return new InboxItemDto(
                selfKey,
                InboxSourceType.NOTIFICATION,
                n.id(),
                n.title(),
                n.body(),
                priority,
                scope,
                n.actionUrl(),
                n.createdAt() != null ? java.time.LocalDateTime.ofInstant(n.createdAt(), java.time.ZoneOffset.UTC) : null,
                sourceState,
                null,
                List.of(),
                canonicalRef,
                1,
                List.of(new InboxItemRef(InboxSourceType.NOTIFICATION, n.id())));
    }
}
