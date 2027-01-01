package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer.NormalizationContext;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.todo.service.TodoDueQueryService;
import com.mannschaft.app.todo.service.TodoDueQueryService.DueTodo;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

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

    @Override
    public List<InboxItemDto> fetch(Long userId, int window) {
        if (window <= 0) {
            return List.of();
        }
        NormalizationContext ctx = currentContext();
        LocalDate today = ctx.now().atZone(ctx.zoneId()).toLocalDate();
        // 近接上限日（ユーザー TZ 暦日）。due_date <= cutoff が「期限切れ ∨ NEAR_DAYS 以内」と等価。
        LocalDate cutoff = today.plusDays(NEAR_DAYS);

        // Phase3 ③：DB 側で「未完了 ∧ 近接/超過」に絞ってから window 件まで取得する（無制限 fetch を根絶）。
        // due_date 昇順（期限切れ→当日→近接）＝集約側 priority 降順（URGENT→HIGH→NORMAL）と整合し、
        // 上位 window 件にこのソースのグローバル上位候補が漏れなく含まれる。
        return todoDueQueryService.findDueTodos(userId, cutoff, window).stream()
                .map(t -> toDto(t, ctx))
                .toList();
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        return todoDueQueryService.isVisibleDueTodo(userId, sourceId);
    }

    private InboxItemDto toDto(DueTodo t, NormalizationContext ctx) {
        // due_date（+ due_time があれば）を occurredAt の LocalDateTime に組み立てる。
        LocalDateTime occurredAt = t.dueDate().atTime(
                t.dueTime() != null ? t.dueTime() : LocalTime.MIDNIGHT);

        InboxPriority priority = priorityNormalizer.normalizeTodoDue(occurredAt, ctx);

        InboxItemDto.ScopeDto scope = new InboxItemDto.ScopeDto(
                t.scopeType() != null ? t.scopeType().name() : null,
                t.scopeId(),
                null);

        // 名寄せ（Phase 3 ①）：TODO は固有実体（畳む相手がいない）＝常に自分自身キー。
        String selfKey = InboxSourceType.TODO_DUE.name() + ":" + t.id();

        return new InboxItemDto(
                selfKey,
                InboxSourceType.TODO_DUE,
                t.id(),
                t.title(),
                t.description(),
                priority,
                scope,
                "/todos/" + t.id(),
                occurredAt,
                InboxState.UNREAD,
                null,
                List.of(),
                selfKey,
                1,
                List.of(new InboxItemRef(InboxSourceType.TODO_DUE, t.id())));
    }

    /** 現在のユーザー TZ で正規化コンテキストを構築する（未セット時は UTC）。 */
    private NormalizationContext currentContext() {
        ZoneId zone = TimezoneContextHolder.get();
        return new NormalizationContext(LocalDateTime.now(), zone);
    }
}
