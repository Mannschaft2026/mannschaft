package com.mannschaft.app.role.repository;

import com.mannschaft.app.role.entity.RolePermissionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * ロール−パーミッション関連リポジトリ。
 */
public interface RolePermissionRepository extends JpaRepository<RolePermissionEntity, Long> {

    List<RolePermissionEntity> findByRoleId(Long roleId);

    /**
     * 指定ロールに既定付与（{@code is_default = true}）されている権限の ID を返す。
     *
     * <p>CMP-261211-1354: 「DEPUTY_ADMIN の既定付与に無い権限＝委譲権限」の判定（{@code DelegatedPermissionPolicy}）に使う。</p>
     */
    @Query("SELECT rp.permissionId FROM RolePermissionEntity rp, RoleEntity r "
            + "WHERE r.id = rp.roleId AND r.name = :roleName AND rp.isDefault = true")
    List<Long> findDefaultPermissionIdsByRoleName(@Param("roleName") String roleName);
}
