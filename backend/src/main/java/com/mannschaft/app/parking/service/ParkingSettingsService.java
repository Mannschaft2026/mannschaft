package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.dto.ParkingSettingsResponse;
import com.mannschaft.app.parking.dto.UpdateSettingsRequest;
import com.mannschaft.app.parking.entity.ParkingSettingsEntity;
import com.mannschaft.app.parking.repository.ParkingSettingsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 駐車場設定サービス。
 *
 * <p>認可根治戦役 Wave2 トランシェ2B: 閲覧は checkMembership を敷設。変更は ADMIN または MANAGE_PARKING 保有者のみ
 * （CMP-261209-0503。従来の checkAdminOrAbove は MANAGE_PARKING の無い DEPUTY_ADMIN も通していた。判定は D-3T 回避のため
 * 入口の {@link ParkingApplicationAccessPolicy#canManage} が行い、結果を {@code canManage} で受ける）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ParkingSettingsService {

    private final ParkingSettingsRepository settingsRepository;
    private final ParkingMapper parkingMapper;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 設定を取得する。存在しない場合はデフォルト値で作成する。
     */
    public ParkingSettingsResponse getSettings(String scopeType, Long scopeId, Long currentUserId) {
        scopeContentAccessGate.checkScopeContentAccess(currentUserId, scopeId, scopeType);
        ParkingSettingsEntity entity = settingsRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseGet(() -> ParkingSettingsEntity.builder()
                        .scopeType(scopeType)
                        .scopeId(scopeId)
                        .build());
        return parkingMapper.toSettingsResponse(entity);
    }

    /**
     * 設定を更新する（ADMIN または MANAGE_PARKING 保有者のみ。非該当は 403 COMMON_002。CMP-261209-0503）。
     *
     * @param canManage 操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public ParkingSettingsResponse updateSettings(String scopeType, Long scopeId, UpdateSettingsRequest request,
                                                  boolean canManage) {
        if (!canManage) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        ParkingSettingsEntity entity = settingsRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseGet(() -> ParkingSettingsEntity.builder()
                        .scopeType(scopeType)
                        .scopeId(scopeId)
                        .build());
        entity.update(request.getMaxSpacesPerUser(), request.getMaxVisitorReservationsPerDay(),
                request.getVisitorReservationMaxDaysAhead(), request.getVisitorReservationRequiresApproval());
        entity.changeVisitorSelfCheckInAllowed(request.getVisitorSelfCheckInAllowed());
        ParkingSettingsEntity saved = settingsRepository.save(entity);
        log.info("駐車場設定更新: scopeType={}, scopeId={}", scopeType, scopeId);
        return parkingMapper.toSettingsResponse(saved);
    }
}
