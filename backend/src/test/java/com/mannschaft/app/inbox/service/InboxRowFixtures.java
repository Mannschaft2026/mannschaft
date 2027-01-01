package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;

/** 受信箱の 2 段の読み取り（判定用の行 → 表示する中身）と、画面に出る形（{@link InboxItemDto}）を相互に変換する試験用の部品。 */
public final class InboxRowFixtures {

    private InboxRowFixtures() {
    }

    /** {@code items} を持つソースとしてアダプタを振る舞わせる（2 段目は、聞かれた ID の中身だけを返す）。 */
    static void stubSource(InboxSourceAdapter adapter, List<InboxItemDto> items) {
        if (!items.isEmpty()) {
            lenient().when(adapter.sourceType()).thenReturn(items.getFirst().sourceType());
        }
        lenient().when(adapter.fetchRows(anyLong(), anyInt()))
                .thenAnswer(call -> rows(items, call.getArgument(1)));
        lenient().when(adapter.fetchContents(anyLong(), any()))
                .thenAnswer(call -> contents(items, call.getArgument(1)));
    }

    static InboxSourceRows rows(List<InboxItemDto> items, int maxItems) {
        return InboxSourceRows.of(items, maxItems, InboxRowFixtures::row);
    }

    static Map<Long, InboxItemContent> contents(List<InboxItemDto> items, List<Long> ids) {
        return items.stream().filter(item -> ids.contains(item.sourceId())).collect(Collectors.toMap(
                InboxItemDto::sourceId, item -> new InboxItemContent(item.title(), item.excerpt(), item.actionUrl())));
    }

    private static InboxItemRow row(InboxItemDto item) {
        return new InboxItemRow(item.sourceType(), item.sourceId(), item.priority(),
                item.occurredAt() != null ? item.occurredAt().toInstant(ZoneOffset.UTC) : null,
                item.state() == InboxState.READ,
                item.scope() != null ? item.scope().type() : null, item.scope() != null ? item.scope().id() : null,
                item.canonicalRef(), item.actionUrl() != null && !item.actionUrl().isBlank());
    }

    /**
     * 実際のアダプタを 2 段とも呼び、画面に出る形へ組み立てる。1 段目の「行き先の有無」が 2 段目の行き先と食い違えば失敗させる
     * （食い違うと、行き先の無い行が名寄せの代表に選ばれる）。
     */
    public static List<InboxItemDto> read(InboxSourceAdapter adapter, Long userId, int maxItems) {
        List<InboxItemRow> rows = adapter.fetchRows(userId, maxItems).rows();
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, InboxItemContent> contents =
                adapter.fetchContents(userId, rows.stream().map(InboxItemRow::sourceId).toList());
        if (!contents.keySet().equals(rows.stream().map(InboxItemRow::sourceId).collect(Collectors.toSet()))) {
            throw new AssertionError("1 段目と 2 段目の項目が違う: " + rows + " / " + contents.keySet());
        }
        return rows.stream().map(row -> item(row, contents.get(row.sourceId()))).toList();
    }

    private static InboxItemDto item(InboxItemRow row, InboxItemContent content) {
        boolean hasActionUrl = content.actionUrl() != null && !content.actionUrl().isBlank();
        if (hasActionUrl != row.hasActionUrl()) {
            throw new AssertionError("行き先の有無が食い違う: " + row + " / " + content);
        }
        return new InboxItemDto(row.id(), row.sourceType(), row.sourceId(), content.title(), content.excerpt(),
                row.priority(), new InboxItemDto.ScopeDto(row.scopeType(), row.scopeId(), null), content.actionUrl(),
                row.occurredAt() != null ? LocalDateTime.ofInstant(row.occurredAt(), ZoneOffset.UTC) : null,
                row.read() ? InboxState.READ : InboxState.UNREAD, null, List.of(), row.canonicalRef(), 1,
                List.of(row.ref()));
    }
}
