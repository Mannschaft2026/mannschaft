package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.dto.InboxItemRef;

import java.time.Instant;

/**
 * 受信箱の 1 段目（全件の判定）で使う、項目 1 件の判定用の行（CMP-270101-0901）。
 *
 * <p>状態・名寄せ・絞り込み・並べ替えに要る値だけを持ち、題名・本文・行き先・ラベルは持たない
 * （表示する 1 ページ分だけを 2 段目の {@link InboxItemContent} で読む。設計書 03 §4）。</p>
 *
 * @param sourceType   ソース種別
 * @param sourceId     各ソース PK
 * @param priority     正規化済みの緊急度
 * @param occurredAt   発生時刻（{@code LocalDateTime} を UTC オフセットで瞬間にしたもの。並べ替えと DTO への復元に使う）
 * @param read         ソース側で既読か
 * @param scopeType    スコープ種別（null 可）
 * @param scopeId      スコープ ID（null 可）
 * @param canonicalRef 名寄せキー（正規化できないものは自分自身のキー）
 * @param hasActionUrl 行き先が空でないか（名寄せの代表選び用）
 */
public record InboxItemRow(
        InboxSourceType sourceType,
        Long sourceId,
        InboxPriority priority,
        Instant occurredAt,
        boolean read,
        String scopeType,
        Long scopeId,
        String canonicalRef,
        boolean hasActionUrl) {

    /** 項目の参照。 */
    public InboxItemRef ref() {
        return new InboxItemRef(sourceType, sourceId);
    }

    /** 複合論理 ID（{@code "{sourceType}:{sourceId}"}）。 */
    public String id() {
        return sourceType.name() + ":" + sourceId;
    }
}
