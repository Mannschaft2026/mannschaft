package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.ShiftAssignmentOverlapException;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;

import java.util.Collection;
import java.util.List;

/**
 * 同じシフト表内の「メンバー → 割当済みの枠の区間」台帳（CMP-261125-2115）。DB には触らない計算クラス。
 *
 * <p><b>試練（red 先行）用の最小の骨組み。</b>全メソッドは未実装で、出陣で実装する。</p>
 */
public final class ShiftAssignmentOverlapLedger {

    private ShiftAssignmentOverlapLedger() {
    }

    /** 同じシフト表の枠（現在の読み取り）から台帳を作る。論理削除済み・割当 JSON が空の枠は台帳に載せない。 */
    public static ShiftAssignmentOverlapLedger of(List<ShiftSlotEntity> scheduleSlots) {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }

    /**
     * {@code slot} に {@code userIds} を割り当てたとき重なる相手を返す（slotId 昇順・(userId, slotId) で重複なし）。
     * {@code slot} 自身と {@code excludedSlotIds} の枠は突き合わせない。
     */
    public List<ShiftAssignmentOverlapException.Conflict> conflicts(
            ShiftSlotEntity slot, Collection<Long> userIds, Collection<Long> excludedSlotIds) {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }

    /** 重なりがあれば {@link ShiftAssignmentOverlapException} を投げる。 */
    public void requireNoConflict(ShiftSlotEntity slot, Collection<Long> userIds, Collection<Long> excludedSlotIds) {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }

    /** 台帳を進める: {@code slot} の現在の区間で {@code userId} を割り当て済みにする。 */
    public void assign(ShiftSlotEntity slot, Long userId) {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }

    /** 台帳を戻す: {@code slot} から {@code userId} を外す。 */
    public void unassign(ShiftSlotEntity slot, Long userId) {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }
}
