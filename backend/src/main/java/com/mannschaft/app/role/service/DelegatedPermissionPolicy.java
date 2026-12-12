package com.mannschaft.app.role.service;

import com.mannschaft.app.role.repository.RolePermissionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 委譲権限（DEPUTY_ADMIN の既定付与に無い権限）の判定（CMP-261211-1354）。
 *
 * <p>権限グループで DEPUTY_ADMIN へ渡すと、DEPUTY_ADMIN がもともと持たない権限を得る。そうした権限を
 * 「委譲権限（ADMIN 専用権限）」とし、それを含むグループの割当を外すことになるロール変更・除名は
 * スコープの ADMIN だけに許す（{@link RolePermissionCleanupService#wouldRemoveAdminOnlyAssignments}）。
 * 権限カタログの {@code adminOnlyGrantable}・権限グループ一覧の {@code containsAdminOnlyPermission} も同じ定義で返す。</p>
 *
 * <p>判定は名前の一覧を持たず、{@code role_permissions} の DEPUTY_ADMIN・{@code is_default=1} の行に無いものを
 * 委譲権限とする（既定拒否）。新しい権限は DEPUTY_ADMIN の既定に入れない限り委譲権限になり、一覧の更新漏れで
 * 穴が開かない（旧 {@code PermissionGroupService.ADMIN_ONLY_GRANTABLE_PERMISSIONS} の 5 件は MANAGE_SHIFTS・
 * MANAGE_CHARTS 等を取りこぼしていた）。</p>
 */
@Component
@RequiredArgsConstructor
public class DelegatedPermissionPolicy {

    private static final String DEPUTY_ADMIN = "DEPUTY_ADMIN";

    private final RolePermissionRepository rolePermissionRepository;

    /** DEPUTY_ADMIN に既定付与されている権限の ID。 */
    public Set<Long> deputyDefaultPermissionIds() {
        return new HashSet<>(rolePermissionRepository.findDefaultPermissionIdsByRoleName(DEPUTY_ADMIN));
    }

    /** 指定の権限 ID 群に委譲権限が 1 つでも含まれるか。 */
    public boolean containsDelegated(Collection<Long> permissionIds) {
        if (permissionIds == null || permissionIds.isEmpty()) {
            return false;
        }
        Set<Long> deputyDefaults = deputyDefaultPermissionIds();
        return permissionIds.stream().filter(Objects::nonNull).anyMatch(id -> !deputyDefaults.contains(id));
    }
}
