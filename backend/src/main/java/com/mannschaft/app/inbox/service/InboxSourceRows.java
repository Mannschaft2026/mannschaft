package com.mannschaft.app.inbox.service;

import java.util.List;
import java.util.function.Function;

/**
 * 1 ソースの判定用の行と、上限で打ち切ったか（CMP-270101-0901）。
 *
 * @param rows      判定用の行（最大で上限件数）
 * @param truncated 上限を超える項目があり、全件ではないか
 */
public record InboxSourceRows(List<InboxItemRow> rows, boolean truncated) {

    /**
     * 上限より 1 件多く（{@code maxItems + 1} 件）読んだ結果から作る。1 件多く返ってきたら「全件ではない」。
     *
     * @param fetched  {@code maxItems + 1} 件を上限に読んだ結果
     * @param maxItems 上限件数
     * @param mapper   判定用の行への変換
     */
    public static <T> InboxSourceRows of(List<T> fetched, int maxItems, Function<T, InboxItemRow> mapper) {
        return new InboxSourceRows(fetched.stream().limit(maxItems).map(mapper).toList(), fetched.size() > maxItems);
    }
}
