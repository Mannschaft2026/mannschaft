package com.mannschaft.app.parking.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 申請レスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class ApplicationResponse {

    private final Long id;
    private final Long spaceId;
    private final Long userId;
    private final Long vehicleId;
    private final String sourceType;
    private final Long listingId;
    private final String status;
    private final Integer priority;
    private final String message;
    private final String rejectionReason;
    private final Integer lotteryNumber;
    private final LocalDateTime decidedAt;
    private final LocalDateTime createdAt;

    @Setter private UserSummary user;
    @Setter private SpaceSummary space;
    @Setter private VehicleSummary vehicle;
    @Setter private Long assignmentId;

    @Schema(name = "ParkingApplicationUserSummary")
    public record UserSummary(Long id, String displayName) {}
    @Schema(name = "ParkingApplicationSpaceSummary")
    public record SpaceSummary(Long id, String spaceNumber, String status) {}
    @Schema(name = "ParkingApplicationVehicleSummary")
    public record VehicleSummary(Long id, String nickname, String vehicleType) {}
}
