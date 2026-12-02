package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.entity.ShiftOverlapAssignmentPurgeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * 重なり割当の一回きり削除の記録表リポジトリ（CMP-261125-2115）。試練用の骨組み。
 */
public interface ShiftOverlapAssignmentPurgeRepository
        extends JpaRepository<ShiftOverlapAssignmentPurgeEntity, UUID> {

    Optional<ShiftOverlapAssignmentPurgeEntity> findBySlotIdAndUserId(Long slotId, Long userId);
}
