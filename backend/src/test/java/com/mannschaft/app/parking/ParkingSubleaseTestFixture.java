package com.mannschaft.app.parking;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseEntity;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.team.entity.TeamEntity;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;

/**
 * サブリース申込の契約テスト（CMP-261124-2329）の初期データ（エンティティの既定値）。
 *
 * <p>バックエンド規約（docs/conventions/backend/08-security.md「テストデータ」）に従い、テストデータは
 * ここで組み立てたエンティティを Repository で保存して作る。手書きの INSERT は使わない
 * （エンティティの必須列・初期値の変更に追従させるため）。各テストは必要な値だけを上書きする。</p>
 */
final class ParkingSubleaseTestFixture {

    private ParkingSubleaseTestFixture() {
        // util
    }

    static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String newSlug() {
        return "s-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    static UserEntity user(String localPart) {
        return UserEntity.builder()
                .email(localPart + "-" + shortUuid() + "@example.com")
                .lastName("PKSL")
                .firstName("テスト")
                .displayName("PKサブリーステスト")
                .isSearchable(true)
                .locale("ja")
                .timezone("Asia/Tokyo")
                .status(UserEntity.UserStatus.ACTIVE)
                .build();
    }

    static TeamEntity team(String name) {
        return TeamEntity.builder()
                .name(name)
                .slug(newSlug())
                .visibility(TeamEntity.Visibility.PUBLIC)
                .supporterEnabled(true)
                .build();
    }

    static OrganizationEntity organization(String name) {
        return OrganizationEntity.builder()
                .name(name)
                .slug(newSlug())
                .orgType(OrganizationEntity.OrgType.OTHER)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(true)
                .build();
    }

    static RegisteredVehicleEntity vehicle(Long ownerUserId) {
        String plate = "ENC-PLATE-" + shortUuid();
        return RegisteredVehicleEntity.builder()
                .userId(ownerUserId)
                .vehicleType(VehicleType.CAR)
                .plateNumber(plate.getBytes(StandardCharsets.UTF_8))
                .plateNumberHash(UUID.randomUUID().toString().replace("-", "")
                        + UUID.randomUUID().toString().replace("-", ""))
                .build();
    }

    static ParkingSpaceEntity space(String scopeType, Long scopeId, String spaceNumber, Long createdBy) {
        return ParkingSpaceEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .spaceNumber(spaceNumber)
                .spaceType(SpaceType.INDOOR)
                .status(SpaceStatus.VACANT)
                .applicationStatus(ApplicationStatus.ACCEPTING)
                .createdBy(createdBy)
                .build();
    }

    static ParkingAssignmentEntity assignment(Long spaceId, Long userId, Long assignedBy) {
        return ParkingAssignmentEntity.builder()
                .spaceId(spaceId)
                .userId(userId)
                .assignedBy(assignedBy)
                .build();
    }

    static ParkingSubleaseEntity openSublease(Long spaceId, Long assignmentId, Long offeredBy) {
        return ParkingSubleaseEntity.builder()
                .spaceId(spaceId)
                .assignmentId(assignmentId)
                .offeredBy(offeredBy)
                .title("貸します")
                .pricePerMonth(BigDecimal.valueOf(10000))
                .paymentMethod(PaymentMethod.DIRECT)
                .availableFrom(LocalDate.now())
                .status(SubleaseStatus.OPEN)
                .build();
    }
}
