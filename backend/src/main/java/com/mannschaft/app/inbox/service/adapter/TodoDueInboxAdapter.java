package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.service.InboxItemContent;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer.NormalizationContext;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.todo.service.TodoDueQueryService;
import com.mannschaft.app.todo.service.TodoDueQueryService.DueTodo;
import com.mannschaft.app.todo.service.TodoDueQueryService.DueTodoContent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * F04.11 統合通知インボックス：TODO_DUE ソースアダプタ（F02.3 todos）。
 *
 * <p>本人担当・{@code status IN (OPEN, IN_PROGRESS)}・{@code due_date} が近接/超過の TODO のみを
 * 統一 DTO へ正規化する（読み取りのみ）。担当の行は脱退しても残るため、いま見られるスコープの TODO だけを
 * todo ドメインの {@link TodoDueQueryService} が返す（CMP-261230-1248）。occurredAt は due_date 基準・既読概念なし（常に UNREAD 相当）。
 * priority は {@link InboxPriorityNormalizer#normalizeTodoDue} で due_date からユーザー TZ 暦日で導出。
 * 設計書: 03_business_logic.md §2。</p>
 */
@Component
@RequiredArgsConstructor
public class TodoDueInboxAdapter implements InboxSourceAdapter {

    /** 「近接」とみなす最大日数（これより先の期限はインボックス対象外）。設計書 §3 の「3 日内」を上限に余裕を持たせる。 */
    private static final long NEAR_DAYS = 3;

    private final TodoDueQueryService todoDueQueryService;
    private final InboxPriorityNormalizer priorityNormalizer;

    @Override
    public InboxSourceType sourceType() {
        return InboxSourceType.TODO_DUE;
    }

    /** 並びは due_date 昇順（期限切れ→当日→近接）＝緊急度の高い順なので、上限で切るときも緊急なものが残る。 */
    @Override
    public InboxSourceRows fetchRows(Long userId, int maxItems) {
        NormalizationContext ctx = currentContext();
        return InboxSourceRows.of(todoDueQueryService.findDueTodos(userId, cutoff(ctx), maxItems + 1),
                maxItems, t -> toRow(t, ctx));
    }

    @Override
    public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
        return todoDueQueryService.findDueTodoContents(userId, cutoff(currentContext()), sourceIds).stream()
                .collect(Collectors.toMap(DueTodoContent::id,
                        t -> new InboxItemContent(t.title(), t.description(), "/todos/" + t.id())));
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        return todoDueQueryService.isVisibleDueTodo(userId, sourceId);
    }

    private InboxItemRow toRow(DueTodo t, NormalizationContext ctx) {
        // due_date（+ due_time があれば）を occurredAt に組み立てる。
        LocalDateTime occurredAt = t.dueDate().atTime(
                t.dueTime() != null ? t.dueTime() : LocalTime.MIDNIGHT);
        // 名寄せ（Phase 3 ①）：TODO は固有実体（畳む相手がいない）＝常に自分自身キー。既読概念はない。
        return new InboxItemRow(InboxSourceType.TODO_DUE, t.id(),
                priorityNormalizer.normalizeTodoDue(occurredAt, ctx), occurredAt.toInstant(ZoneOffset.UTC), false,
                t.scopeType() != null ? t.scopeType().name() : null, t.scopeId(),
                InboxSourceType.TODO_DUE.name() + ":" + t.id(), true);
    }

    /** 近接上限日（ユーザー TZ 暦日）。due_date <= cutoff が「期限切れ ∨ NEAR_DAYS 以内」と等価。 */
    private static LocalDate cutoff(NormalizationContext ctx) {
        return ctx.now().atZone(ctx.zoneId()).toLocalDate().plusDays(NEAR_DAYS);
    }

    /** 現在のユーザー TZ で正規化コンテキストを構築する（未セット時は UTC）。 */
    private NormalizationContext currentContext() {
        ZoneId zone = TimezoneContextHolder.get();
        return new NormalizationContext(LocalDateTime.now(), zone);
    }
}
