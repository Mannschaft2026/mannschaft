package com.mannschaft.app.equipment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.equipment.EquipmentErrorCode;
import com.mannschaft.app.equipment.EquipmentScopeType;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 指定スコープ内の備品を確認し、そのスコープの管理権限を検証する。 */
@Component
@RequiredArgsConstructor
public class EquipmentItemWriteAccessGuard {

    private final EquipmentItemRepository items;
    private final AccessControlService accessControl;
    private final EquipmentWriteLifecycle lifecycle;

    EquipmentWriteLifecycle.Snapshot requireItemAdmin(
            EquipmentScopeType type, Long scopeId, Long itemId, Long userId) {
        var snapshot = lifecycle.capture(type, scopeId);
        // 指定スコープ内に存在しない備品は従来どおり認可の前に404とする。
        switch (type) {
            case TEAM -> findTeamItemOrThrow(scopeId, itemId);
            case ORGANIZATION -> findOrgItemOrThrow(scopeId, itemId);
        }
        accessControl.checkAdminOrAbove(userId, scopeId, type.name());
        lifecycle.requireLiveParent(snapshot);
        return snapshot;
    }

    EquipmentItemEntity findTeamItemOrThrow(Long teamId, Long itemId) {
        return items.findByIdAndTeamId(itemId, teamId)
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND));
    }

    EquipmentItemEntity findOrgItemOrThrow(Long orgId, Long itemId) {
        return items.findByIdAndOrganizationId(itemId, orgId)
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND));
    }
}
