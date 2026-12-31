package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 受信箱で 1 枚に畳まれる項目（{@code canonicalRef} が同じ項目）を引く索引（CMP-261231-2120）。
 *
 * <p>受信箱の画面は {@code groupMembers} を持つので全員へ操作を送れるが、通知一覧は通知 1 件しか知らない。
 * 1 件だけスヌーズすると、畳んだカードの状態は未処理側が勝つため受信箱に残る。サーバー側で同じ畳み込みの相手を引くために使う。</p>
 */
public final class InboxFoldIndex {

    private final Map<InboxItemRef, String> canonicalByRef = new HashMap<>();
    private final Map<String, List<InboxItemRef>> refsByCanonical = new LinkedHashMap<>();

    InboxFoldIndex(List<InboxItemDto> items) {
        for (InboxItemDto item : items) {
            InboxItemRef ref = new InboxItemRef(item.sourceType(), item.sourceId());
            String canonicalRef = InboxAggregationService.foldKey(item);
            if (canonicalByRef.putIfAbsent(ref, canonicalRef) == null) {
                refsByCanonical.computeIfAbsent(canonicalRef, key -> new ArrayList<>()).add(ref);
            }
        }
    }

    /** 索引に載っている項目か（取得の上限より古い項目は載らない）。 */
    boolean contains(InboxItemRef ref) {
        return canonicalByRef.containsKey(ref);
    }

    /** 同じカードに畳まれる相手（自分を除く。出現順）。 */
    List<InboxItemRef> companionsOf(InboxItemRef ref) {
        String canonicalRef = canonicalByRef.get(ref);
        return canonicalRef == null ? List.of() : companionsOf(canonicalRef, ref);
    }

    /** {@code canonicalRef} が同じ項目（自分を除く。出現順）。 */
    List<InboxItemRef> companionsOf(String canonicalRef, InboxItemRef self) {
        return refsByCanonical.getOrDefault(canonicalRef, List.of()).stream()
                .filter(ref -> !ref.equals(self))
                .toList();
    }
}
