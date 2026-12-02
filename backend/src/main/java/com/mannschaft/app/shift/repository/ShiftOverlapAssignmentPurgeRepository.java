package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ShiftOverlapPurgeAction;
import com.mannschaft.app.shift.entity.ShiftOverlapAssignmentPurgeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 重なり割当の一回きり削除の記録表リポジトリ（CMP-261125-2115）。
 */
public interface ShiftOverlapAssignmentPurgeRepository
        extends JpaRepository<ShiftOverlapAssignmentPurgeEntity, UUID> {

    Optional<ShiftOverlapAssignmentPurgeEntity> findBySlotIdAndUserId(Long slotId, Long userId);

    /** 指定の枠群について、すでに記録した（slot, user）を返す（再実行の冪等判定用）。 */
    List<ShiftOverlapAssignmentPurgeEntity> findAllBySlotIdIn(Collection<Long> slotIds);

    /** 後始末（予算消化・ToDo）が未了の行。PURGED を渡す。 */
    List<ShiftOverlapAssignmentPurgeEntity> findAllByActionAndAftermathCompletedAtIsNullOrderBySlotIdAscUserIdAsc(
            ShiftOverlapPurgeAction action);

    /** 未復元の行のシフト表 ID（復元の走査単位）。PURGED を渡す。 */
    List<ShiftOverlapAssignmentPurgeEntity> findAllByActionAndRestoredAtIsNullOrderByScheduleIdAscSlotIdAscUserIdAsc(
            ShiftOverlapPurgeAction action);

    /** 指定シフト表の未復元の行。PURGED を渡す。 */
    List<ShiftOverlapAssignmentPurgeEntity> findAllByScheduleIdAndActionAndRestoredAtIsNullOrderBySlotIdAscUserIdAsc(
            Long scheduleId, ShiftOverlapPurgeAction action);
}
