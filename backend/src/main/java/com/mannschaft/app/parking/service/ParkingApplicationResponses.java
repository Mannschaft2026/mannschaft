package com.mannschaft.app.parking.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.dto.ApplicationResponse;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.RegisteredVehicleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 認可済みの返却ページに含まれる ID の表示情報をまとめて解決する。 */
@Component
@RequiredArgsConstructor
class ParkingApplicationResponses {

    private final ParkingMapper mapper;
    private final ParkingSpaceRepository spaces;
    private final RegisteredVehicleRepository vehicles;
    private final UserStatusLookupService users;

    Function<ParkingApplicationEntity, ApplicationResponse> forApplications(
            List<ParkingApplicationEntity> applications, Map<Long, Long> assignmentIds) {
        if (applications.isEmpty()) {
            return mapper::toApplicationResponse;
        }
        Map<Long, String> names = users.findDisplayNames(
                applications.stream().map(ParkingApplicationEntity::getUserId).distinct().toList());
        Map<Long, ParkingSpaceEntity> bySpace = spaces.findAllById(
                        applications.stream().map(ParkingApplicationEntity::getSpaceId).distinct().toList())
                .stream().collect(Collectors.toMap(ParkingSpaceEntity::getId, Function.identity()));
        Map<Long, RegisteredVehicleEntity> byVehicle = vehicles.findAllById(applications.stream()
                        .map(ParkingApplicationEntity::getVehicleId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(RegisteredVehicleEntity::getId, Function.identity()));

        return application -> {
            ApplicationResponse response = mapper.toApplicationResponse(application);
            Long userId = application.getUserId();
            String name = names.get(userId);
            if (name != null) {
                response.setUser(new ApplicationResponse.UserSummary(userId, name));
            }
            ParkingSpaceEntity space = bySpace.get(application.getSpaceId());
            if (space != null) {
                response.setSpace(new ApplicationResponse.SpaceSummary(
                        space.getId(), space.getSpaceNumber(), space.getStatus().name()));
            }
            RegisteredVehicleEntity vehicle = byVehicle.get(application.getVehicleId());
            if (vehicle != null && userId.equals(vehicle.getUserId())) {
                response.setVehicle(new ApplicationResponse.VehicleSummary(
                        vehicle.getId(), vehicle.getNickname(), vehicle.getVehicleType().name()));
            }
            response.setAssignmentId(assignmentIds.get(application.getId()));
            return response;
        };
    }
}
