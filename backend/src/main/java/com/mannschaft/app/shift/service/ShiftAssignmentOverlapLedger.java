package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.ShiftAssignmentOverlapException;
import com.mannschaft.app.shift.ShiftAssignmentOverlapException.Conflict;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 同じシフト表内の「メンバー → 割当済みの枠の区間」台帳（CMP-261125-2115）。DB には触らない計算クラス。
 *
 * <p>同じメンバーが、同じシフト表の時間の重なる別の枠へ同時に入ることを拒否するための判定を一箇所に集める。
 * 区間の規則は {@link ShiftAssignmentOverlapDetector}（半開区間・日またぎ展開）をそのまま使う。
 * 別のシフト表・別チームとは突き合わせない（マスター裁定 R1）ので、台帳は 1 つのシフト表の枠だけから作る。</p>
 *
 * <h2>呼び出し側の前提</h2>
 * <ul>
 *   <li>親スケジュールを {@code FOR UPDATE} で取得済みであること（同じシフト表の割当操作を直列化する）</li>
 *   <li>枠は {@code ShiftSlotRepository#findByScheduleIdForShare}（現在読み取り）で読むこと。通常の読み取りでは、
 *       親ロック待機中に他の操作がコミットした割当を REPEATABLE READ のスナップショットで見逃す</li>
 *   <li>永続化コンテキストに既にある枠は、{@code FOR SHARE} で読み直しても状態が更新されない。
 *       枠を書き換える前（{@code applyUpdate} など）に台帳を作り、判定すること</li>
 * </ul>
 *
 * <p>自動割当の Greedy のように「提案の段階」で使うときは、通常の読み取りの枠から作ってよい。</p>
 *
 * <p>スレッドセーフではない（1 リクエスト・1 トランザクションの中で使い捨てる）。</p>
 */
public final class ShiftAssignmentOverlapLedger {

    /** 台帳に載せる 1 区間。 */
    private record Span(Long slotId, LocalDate slotDate, LocalTime startTime, LocalTime endTime,
                        boolean endsNextDay) {

        static Span of(ShiftSlotEntity slot) {
            return new Span(slot.getId(), slot.getSlotDate(), slot.getStartTime(), slot.getEndTime(),
                    slot.isEndsNextDay());
        }

        boolean overlaps(LocalDate date, LocalTime start, LocalTime end, boolean nextDay) {
            return ShiftAssignmentOverlapDetector.overlaps(
                    slotDate, startTime, endTime, endsNextDay,
                    date, start, end, nextDay);
        }
    }

    /** ユーザー ID → （枠 ID → 区間）。 */
    private final Map<Long, Map<Long, Span>> spansByUser;

    private ShiftAssignmentOverlapLedger(Map<Long, Map<Long, Span>> spansByUser) {
        this.spansByUser = spansByUser;
    }

    /** 同じシフト表の枠（現在の読み取り）から台帳を作る。論理削除済み・割当 JSON が空の枠は台帳に載せない。 */
    public static ShiftAssignmentOverlapLedger of(List<ShiftSlotEntity> scheduleSlots) {
        Map<Long, Map<Long, Span>> spansByUser = new HashMap<>();
        for (ShiftSlotEntity slot : scheduleSlots) {
            if (slot.getDeletedAt() != null) {
                continue;
            }
            Span span = Span.of(slot);
            for (Long userId : ShiftAssignedUserIds.parse(slot.getAssignedUserIds())) {
                if (userId != null) {
                    spansByUser.computeIfAbsent(userId, k -> new LinkedHashMap<>()).put(span.slotId(), span);
                }
            }
        }
        return new ShiftAssignmentOverlapLedger(spansByUser);
    }

    /**
     * {@code slot} に {@code userIds} を割り当てたとき重なる相手を返す（slotId 昇順・(userId, slotId) で重複なし）。
     * {@code slot} 自身と {@code excludedSlotIds} の枠は突き合わせない。
     */
    public List<Conflict> conflicts(ShiftSlotEntity slot, Collection<Long> userIds,
                                    Collection<Long> excludedSlotIds) {
        return conflicts(slot.getId(), slot.getSlotDate(), slot.getStartTime(), slot.getEndTime(),
                slot.isEndsNextDay(), userIds, excludedSlotIds);
    }

    /**
     * 枠の日付・時刻を<b>変更した後の値</b>で重なる相手を返す（枠更新 E4 の変更前判定用）。
     * 枠エンティティを書き換える前に判定できる。
     *
     * @param selfSlotId 判定する枠の ID（自身は突き合わせない）
     */
    public List<Conflict> conflicts(Long selfSlotId, LocalDate slotDate, LocalTime startTime, LocalTime endTime,
                                    boolean endsNextDay, Collection<Long> userIds,
                                    Collection<Long> excludedSlotIds) {
        Set<Long> distinctUsers = new LinkedHashSet<>(userIds);
        List<Conflict> result = new ArrayList<>();
        for (Long userId : distinctUsers) {
            Map<Long, Span> spans = spansByUser.get(userId);
            if (spans == null) {
                continue;
            }
            for (Span span : spans.values()) {
                if (span.slotId().equals(selfSlotId) || excludedSlotIds.contains(span.slotId())) {
                    continue;
                }
                if (span.overlaps(slotDate, startTime, endTime, endsNextDay)) {
                    result.add(new Conflict(userId, span.slotId(), span.slotDate(), span.startTime(),
                            span.endTime(), span.endsNextDay()));
                }
            }
        }
        result.sort(Comparator.comparing(Conflict::slotId).thenComparing(Conflict::userId));
        return result;
    }

    /** 重なりがあれば {@link ShiftAssignmentOverlapException} を投げる。 */
    public void requireNoConflict(ShiftSlotEntity slot, Collection<Long> userIds,
                                  Collection<Long> excludedSlotIds) {
        throwIfAny(conflicts(slot, userIds, excludedSlotIds));
    }

    /** 変更後の値で判定し、重なりがあれば {@link ShiftAssignmentOverlapException} を投げる。 */
    public void requireNoConflict(Long selfSlotId, LocalDate slotDate, LocalTime startTime, LocalTime endTime,
                                  boolean endsNextDay, Collection<Long> userIds,
                                  Collection<Long> excludedSlotIds) {
        throwIfAny(conflicts(selfSlotId, slotDate, startTime, endTime, endsNextDay, userIds, excludedSlotIds));
    }

    private static void throwIfAny(List<Conflict> conflicts) {
        if (!conflicts.isEmpty()) {
            throw new ShiftAssignmentOverlapException(conflicts);
        }
    }

    /** 台帳を進める: {@code slot} の現在の区間で {@code userId} を割り当て済みにする。 */
    public void assign(ShiftSlotEntity slot, Long userId) {
        spansByUser.computeIfAbsent(userId, k -> new LinkedHashMap<>()).put(slot.getId(), Span.of(slot));
    }

    /** 台帳を戻す: {@code slot} から {@code userId} を外す。 */
    public void unassign(ShiftSlotEntity slot, Long userId) {
        Map<Long, Span> spans = spansByUser.get(userId);
        if (spans != null) {
            spans.remove(slot.getId());
        }
    }
}
