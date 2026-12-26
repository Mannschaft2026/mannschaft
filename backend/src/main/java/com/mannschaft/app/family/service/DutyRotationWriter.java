package com.mannschaft.app.family.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.family.FamilyErrorCode;
import com.mannschaft.app.family.RotationType;
import com.mannschaft.app.family.dto.DutyRotationRequest;
import com.mannschaft.app.family.entity.DutyRotationEntity;
import com.mannschaft.app.family.repository.DutyRotationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 当番ローテーションの書き込みだけを行う部品（CMP-261224-0933）。
 *
 * <p>権限と担当メンバーの確認（role / membership ドメインの読み取り）は {@link DutyRotationService} が
 * TX の外で済ませる。本クラスの TX は duty_rotations だけを扱う。</p>
 */
@Component
@RequiredArgsConstructor
public class DutyRotationWriter {

    private static final int MAX_DUTIES_PER_TEAM = 10;

    private final DutyRotationRepository dutyRotationRepository;

    @Transactional
    public DutyRotationEntity create(Long teamId, Long userId, DutyRotationRequest request,
                                     RotationType rotationType, String memberOrderJson) {
        long count = dutyRotationRepository.countByTeamIdAndDeletedAtIsNull(teamId);
        if (count >= MAX_DUTIES_PER_TEAM) { throw new BusinessException(FamilyErrorCode.FAMILY_017); }
        return dutyRotationRepository.save(DutyRotationEntity.builder()
                .teamId(teamId).dutyName(request.getDutyName()).rotationType(rotationType)
                .memberOrder(memberOrderJson).startDate(request.getStartDate())
                .icon(request.getIcon()).isEnabled(request.getIsEnabled() != null ? request.getIsEnabled() : true)
                .createdBy(userId).build());
    }

    @Transactional
    public DutyRotationEntity update(Long teamId, Long dutyId, DutyRotationRequest request,
                                     RotationType rotationType, String memberOrderJson) {
        DutyRotationEntity entity = findInTeamOrThrow(teamId, dutyId);
        entity.update(request.getDutyName(), rotationType != null ? rotationType : entity.getRotationType(),
                memberOrderJson, request.getStartDate(), request.getIcon(),
                request.getIsEnabled() != null ? request.getIsEnabled() : entity.getIsEnabled());
        return entity;
    }

    @Transactional
    public void delete(Long teamId, Long dutyId) {
        findInTeamOrThrow(teamId, dutyId).softDelete();
    }

    /**
     * 当番を取得し、entity 由来の teamId とパス teamId の一致を検証する。
     * 不一致（他チームの当番 ID 指定 = BOLA）は存在秘匿のため FAMILY_016（404）を返す。
     */
    private DutyRotationEntity findInTeamOrThrow(Long teamId, Long dutyId) {
        return dutyRotationRepository.findByIdAndDeletedAtIsNull(dutyId)
                .filter(entity -> entity.getTeamId().equals(teamId))
                .orElseThrow(() -> new BusinessException(FamilyErrorCode.FAMILY_016));
    }
}
