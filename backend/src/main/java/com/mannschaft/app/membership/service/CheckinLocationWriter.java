package com.mannschaft.app.membership.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.common.token.PlaintextSecretRequired;
import com.mannschaft.app.membership.MembershipErrorCode;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.dto.CheckinLocationResponse;
import com.mannschaft.app.membership.dto.CreateCheckinLocationRequest;
import com.mannschaft.app.membership.dto.DeleteLocationResponse;
import com.mannschaft.app.membership.dto.UpdateCheckinLocationRequest;
import com.mannschaft.app.membership.entity.CheckinLocationEntity;
import com.mannschaft.app.membership.repository.CheckinLocationRepository;
import com.mannschaft.app.membership.repository.MemberCardCheckinRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static com.mannschaft.app.membership.service.CheckinLocationService.findLocationOrThrow;

/** 認可後の拠点保存を、親スコープの論理削除と直列化する。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CheckinLocationWriter {

    private static final int MAX_LOCATIONS_PER_SCOPE = 20;

    private final CheckinLocationRepository locationRepository;
    private final MemberCardCheckinRepository checkinRepository;
    private final QrTokenService qrTokenService;
    private final ScopeLifecycleLockService lifecycleLockService;
    @Qualifier("wallClock")
    private final Clock wallClock;

    @PlaintextSecretRequired(reason = "チェックイン拠点の QR を管理者に何度でも見せるため平文で保持する。署名付き短命 QR への移行は別 CMP")
    @Transactional
    ApiResponse<CheckinLocationResponse> createLocation(
            Optional<ExpectedGeneration> expected, ScopeType scopeType, Long scopeId,
            CreateCheckinLocationRequest request, Long userId) {
        lockScope(expected);

        // 拠点数上限チェック
        long currentCount = locationRepository.countByScopeTypeAndScopeIdAndDeletedAtIsNull(scopeType, scopeId);
        if (currentCount >= MAX_LOCATIONS_PER_SCOPE) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_020);
        }

        CheckinLocationEntity location = CheckinLocationEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .name(request.getName())
                .locationCode(UUID.randomUUID().toString())
                .locationSecret(qrTokenService.generateSecret())
                .isActive(true)
                .autoCompleteReservation(
                        request.getAutoCompleteReservation() != null
                                ? request.getAutoCompleteReservation() : true)
                .createdBy(userId)
                .build();

        locationRepository.save(location);

        log.info("チェックイン拠点作成: locationId={}, scopeType={}, scopeId={}",
                location.getId(), scopeType, scopeId);

        CheckinLocationResponse response = new CheckinLocationResponse(
                location.getId(), location.getName(), location.getLocationCode(),
                location.getIsActive(), location.getAutoCompleteReservation(),
                0L, location.getCreatedAt());

        return ApiResponse.of(response);
    }

    @Transactional
    ApiResponse<CheckinLocationResponse> updateLocation(
            Optional<ExpectedGeneration> expected, ScopeType scopeType, Long scopeId, Long locationId,
            UpdateCheckinLocationRequest request) {
        lockScope(expected);

        CheckinLocationEntity location = findLocationOrThrow(locationRepository, scopeType, scopeId, locationId);

        location.update(request.getName(), request.getIsActive(), request.getAutoCompleteReservation());
        locationRepository.save(location);

        log.info("チェックイン拠点更新: locationId={}", locationId);

        LocalDateTime todayStart = LocalDate.now(wallClock).atStartOfDay();
        long todayCount = checkinRepository.countByCheckinLocationIdAndCheckedInAtAfter(
                location.getId(), todayStart);

        CheckinLocationResponse response = new CheckinLocationResponse(
                location.getId(), location.getName(), location.getLocationCode(),
                location.getIsActive(), location.getAutoCompleteReservation(),
                todayCount, location.getCreatedAt());

        return ApiResponse.of(response);
    }

    @Transactional
    ApiResponse<DeleteLocationResponse> deleteLocation(
            Optional<ExpectedGeneration> expected, ScopeType scopeType, Long scopeId, Long locationId) {
        lockScope(expected);

        CheckinLocationEntity location = findLocationOrThrow(locationRepository, scopeType, scopeId, locationId);

        location.softDelete();
        locationRepository.save(location);

        log.info("チェックイン拠点削除: locationId={}", locationId);

        return ApiResponse.of(new DeleteLocationResponse(location.getId(), location.getDeletedAt()));
    }

    private void lockScope(Optional<ExpectedGeneration> expected) {
        expected.ifPresent(scope -> lifecycleLockService.lockAndCheckGeneration(
                scope.kind(), scope.id(), scope.generation(), scope.rejectionCode()));
    }
}
