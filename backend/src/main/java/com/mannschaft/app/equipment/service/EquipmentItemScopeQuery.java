package com.mannschaft.app.equipment.service;

import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 備品がパスのスコープ（チーム・組織）に属するかの照会（CMP-261124-0159 PR-Z2）。
 *
 * <p>備品補充リンク（advertising ドメインの {@code EquipmentReplenishLinkController}）は、パスのスコープで管理者を確かめた後、
 * 備品を ID だけで引いていたため、別チーム・別組織の備品の ASIN（補充リンク）を自スコープの URL で取得できた。
 * 同コントローラはコンストラクタ署名が凍結ストア（D-5）の照合キーに載っていて依存を足せないため、
 * {@code @PreAuthorize} の SpEL から本部品を参照する（{@code @equipmentItemScopeQuery}）。
 * 属さない備品と存在しない備品は同じ偽を返し、呼び出し側では同一の拒否（403 {@code COMMON_002}）になる（存在を漏らさない）。</p>
 *
 * <p>判定は既存の {@link EquipmentItemRepository#findByIdAndTeamId} / {@link EquipmentItemRepository#findByIdAndOrganizationId}
 * への委譲で、論理削除済みは含めない（エンティティの {@code @SQLRestriction}）。トランザクションは開かない。</p>
 */
@Component("equipmentItemScopeQuery")
@RequiredArgsConstructor
public class EquipmentItemScopeQuery {

    private final EquipmentItemRepository equipmentItemRepository;

    /** 備品がチームに属するか。ID が null なら照会せず偽。 */
    public boolean belongsToTeam(Long equipmentItemId, Long teamId) {
        if (equipmentItemId == null || teamId == null) {
            return false;
        }
        return equipmentItemRepository.findByIdAndTeamId(equipmentItemId, teamId).isPresent();
    }

    /** 備品が組織に属するか。ID が null なら照会せず偽。 */
    public boolean belongsToOrganization(Long equipmentItemId, Long organizationId) {
        if (equipmentItemId == null || organizationId == null) {
            return false;
        }
        return equipmentItemRepository.findByIdAndOrganizationId(equipmentItemId, organizationId).isPresent();
    }
}
