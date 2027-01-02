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
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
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

    // 補助領域の1文字を予約する。手入力が一致しても、Java の500コード単位内なら
    // MySQL の500文字列には同じマーカー1文字を足して格納できる。
    private static final String MARKER = "\uDB80\uDC00";
    static final String OTHER_APPROVED = MARKER + "otherApproved";
    static final String LOTTERY_LOST = MARKER + "lotteryLost";

    private final ParkingMapper mapper;
    private final ParkingSpaceRepository spaces;
    private final RegisteredVehicleRepository vehicles;
    private final UserStatusLookupService users;
    private final MessageSource messages;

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
            ApplicationResponse response = toResponse(application);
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

    static String storeManualReason(String reason) {
        return internalReasonKey(reason) == null ? reason : MARKER + reason;
    }

    ApplicationResponse toResponse(ParkingApplicationEntity application) {
        String reason = application.getRejectionReason();
        String key = internalReasonKey(reason);
        if (key == null) {
            return mapper.toApplicationResponse(application);
        }
        String visibleReason = reason.startsWith(MARKER + MARKER)
                ? reason.substring(MARKER.length())
                : messages.getMessage("parking.application.rejection." + key, null, LocaleContextHolder.getLocale());
        return mapper.toApplicationResponse(application, visibleReason);
    }

    private static String internalReasonKey(String reason) {
        if (reason == null || !reason.startsWith(MARKER)) {
            return null;
        }
        int offset = MARKER.length();
        while (reason.startsWith(MARKER, offset)) {
            offset += MARKER.length();
        }
        String token = MARKER + reason.substring(offset);
        return switch (token) {
            case OTHER_APPROVED -> "otherApproved";
            case LOTTERY_LOST -> "lotteryLost";
            default -> null;
        };
    }
}
