package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.parking.ParkingErrorCode;
import com.mannschaft.app.parking.SpaceStatus;
import com.mannschaft.app.parking.dto.AssignRequest;
import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingSettingsEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.repository.ParkingAssignmentRepository;
import com.mannschaft.app.parking.repository.ParkingSettingsRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.RegisteredVehicleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 認可済みの変更トランザクション内で、区画・利用者のロックを保持して呼ぶ割当処理。 */
@Component
@RequiredArgsConstructor
public class ParkingAssignmentWriter {

    private final ParkingAssignmentRepository assignments;
    private final ParkingSettingsRepository settings;
    private final ParkingSpaceRepository spaces;
    private final RegisteredVehicleRepository vehicles;

    void requireVacant(ParkingSpaceEntity space) {
        if (space.getStatus() != SpaceStatus.VACANT || assignments.existsBySpaceIdAndReleasedAtIsNull(space.getId())) {
            throw new BusinessException(ParkingErrorCode.SPACE_NOT_VACANT);
        }
    }

    void requireAvailableResources(ParkingSpaceEntity space, Long userId, Long vehicleId, ParkingErrorCode limitCode) {
        int maxSpaces = settings.findByScopeTypeAndScopeId(space.getScopeType(), space.getScopeId())
                .map(ParkingSettingsEntity::getMaxSpacesPerUser).orElse(1);
        if (assignments.countByUserIdAndReleasedAtIsNull(userId) >= maxSpaces) {
            throw new BusinessException(limitCode);
        }
        if (vehicleId != null) {
            vehicles.findOwnedForUpdate(vehicleId, userId)
                    .orElseThrow(() -> new BusinessException(ParkingErrorCode.VEHICLE_NOT_FOUND));
            if (assignments.existsByVehicleIdAndReleasedAtIsNull(vehicleId)) {
                throw new BusinessException(ParkingErrorCode.VEHICLE_ALREADY_ASSIGNED);
            }
        }
    }

    ParkingAssignmentEntity assign(ParkingSpaceEntity space, AssignRequest request, Long actor, ParkingErrorCode limitCode) {
        requireVacant(space);
        requireAvailableResources(space, request.getUserId(), request.getVehicleId(), limitCode);
        ParkingAssignmentEntity assignment = assignments.save(ParkingAssignmentEntity.builder()
                .spaceId(space.getId())
                .userId(request.getUserId())
                .vehicleId(request.getVehicleId())
                .assignedBy(actor)
                .contractStartDate(request.getContractStartDate())
                .contractEndDate(request.getContractEndDate())
                .build());
        space.changeStatus(SpaceStatus.OCCUPIED);
        space.resetApplicationStatus();
        spaces.save(space);
        return assignment;
    }
}
