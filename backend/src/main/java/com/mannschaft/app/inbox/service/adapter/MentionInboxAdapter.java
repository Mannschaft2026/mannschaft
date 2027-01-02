package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.service.InboxDedupeKeyResolver;
import com.mannschaft.app.inbox.service.InboxItemContent;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.mention.service.MentionInboxQueryService;
import com.mannschaft.app.mention.service.MentionInboxQueryService.MentionContent;
import com.mannschaft.app.mention.service.MentionInboxQueryService.MentionRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * F04.11 統合通知インボックス：MENTION ソースアダプタ（F04.1 mentions）。
 *
 * <p>本人宛て（{@code mentioned_user_id} 一致）のメンションを作成日時降順で取得し、統一 DTO へ正規化する
 * （読み取りのみ・書き込み越境なし＝CLAUDE.md 原則5）。title/excerpt は {@code content_snippet}、
 * occurredAt は {@code created_at}、priority は一律 {@link InboxPriority#HIGH}（本人宛て直接言及・01 §3.2）。
 * actionUrl は {@code target_type + target_id} から {@code MentionService} と同じ規則で導出する。
 * 設計書: 03_business_logic.md §2・04_security_operations.md §1.2。</p>
 */
@Component
@RequiredArgsConstructor
public class MentionInboxAdapter implements InboxSourceAdapter {

    private final MentionInboxQueryService mentionInboxQueryService;
    private final InboxPriorityNormalizer priorityNormalizer;
    private final InboxDedupeKeyResolver dedupeKeyResolver;

    @Override
    public InboxSourceType sourceType() {
        return InboxSourceType.MENTION;
    }

    @Override
    public InboxSourceRows fetchRows(Long userId, int maxItems) {
        return InboxSourceRows.of(mentionInboxQueryService.findRows(userId, maxItems + 1), maxItems, this::toRow);
    }

    @Override
    public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
        return mentionInboxQueryService.findContents(userId, sourceIds).stream()
                .collect(Collectors.toMap(MentionContent::id, m -> new InboxItemContent(
                        m.contentSnippet(), m.contentSnippet(), resolveUrl(m.targetType(), m.targetId()))));
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        return mentionInboxQueryService.isVisibleTo(userId, sourceId);
    }

    /**
     * 名寄せ（Phase 3 ①）：メンションの終端 targetType + targetId を正規化。
     * TIMELINE_COMMENT 等の ReferenceType 未マッピング語は正規化不能＝自分自身キーで畳まない。
     */
    private InboxItemRow toRow(MentionRow m) {
        return new InboxItemRow(InboxSourceType.MENTION, m.id(),
                priorityNormalizer.normalize(InboxSourceType.MENTION, null), m.createdAt(), m.read(), null, null,
                dedupeKeyResolver.canonicalRefOrSelf(m.targetType(), m.targetId(),
                        InboxSourceType.MENTION.name() + ":" + m.id()), true);
    }

    /**
     * {@code target_type + target_id} から遷移先 URL を導出する（{@code MentionService.resolveUrl} と同一規則）。
     */
    private String resolveUrl(String targetType, Long targetId) {
        if (targetType == null) {
            return "/";
        }
        return switch (targetType) {
            case "TIMELINE_POST" -> "/timeline/" + targetId;
            case "CHAT_MESSAGE" -> "/chat?message=" + targetId;
            case "TIMELINE_COMMENT" -> "/timeline/" + targetId;
            case "BULLETIN_THREAD" -> "/bulletin/" + targetId;
            default -> "/";
        };
    }
}
