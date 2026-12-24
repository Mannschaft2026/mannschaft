package com.mannschaft.app.role.service;

import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** ロール変更・離脱と同一トランザクションで不適格なpermission group割当を除去する。 */
@Service
@RequiredArgsConstructor
public class RolePermissionCleanupService {

    private final PermissionGroupRepository permissionGroupRepository;
    private final UserPermissionGroupRepository userPermissionGroupRepository;

    /**
     * 対象ユーザーが当該スコープ（TEAM / ORGANIZATION）の権限グループの割当を 1 件でも持つかを返す（CMP-261211-1354）。
     *
     * <p>マスター裁定（2026-12-15）: 割当を持つメンバーの降格・昇格・除名・ブロックはスコープの ADMIN だけに許す。
     * 割当は ADMIN だけが付けられるので、DEPUTY_ADMIN が割当を外す結果になる操作で ADMIN の委譲を剥がせないようにする。
     * 判定は割当の権限の中身（権限名）を見ない。判定結果の扱い（ADMIN 以外の拒否）は呼び出し側（RoleService・BlockService）が担う。
     * 本クラスは AccessControlService（→ RoleService に依存）を持たない。依存の向きを保つため。</p>
     */
    public boolean hasAssignmentsInScope(Long userId, Long scopeId, String scopeType) {
        List<Long> scopeGroupIds = mismatchedGroupIds(scopeId, scopeType, null);
        if (scopeGroupIds.isEmpty()) {
            return false;
        }
        return userPermissionGroupRepository.existsByUserIdAndGroupIdIn(userId, scopeGroupIds);
    }

    private List<Long> mismatchedGroupIds(Long scopeId, String scopeType, String effectiveRoleName) {
        return ("TEAM".equals(scopeType)
                ? permissionGroupRepository.findByTeamId(scopeId)
                : permissionGroupRepository.findByOrganizationId(scopeId)).stream()
                .filter(group -> effectiveRoleName == null || group.getTargetRole() == null
                        || !effectiveRoleName.equals(group.getTargetRole().name()))
                .map(PermissionGroupEntity::getId)
                .toList();
    }

    @Transactional
    public void removeMismatched(Long userId, Long scopeId, String scopeType, String effectiveRoleName) {
        List<Long> groupIds = mismatchedGroupIds(scopeId, scopeType, effectiveRoleName);
        if (!groupIds.isEmpty()) {
            userPermissionGroupRepository.deleteByUserIdAndGroupIdIn(userId, groupIds);
        }
    }
}
