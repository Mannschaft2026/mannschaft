package com.mannschaft.app.role.repository;

import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

/**
 * パーミッショングループ−パーミッション関連リポジトリ。
 */
public interface PermissionGroupPermissionRepository extends JpaRepository<PermissionGroupPermissionEntity, Long> {

    List<PermissionGroupPermissionEntity> findByGroupId(Long groupId);

    /** 複数グループの紐付けを 1 回の問い合わせで取る（ロック保持中の N+1 を避ける。BACKEND_CODING_CONVENTION）。 */
    List<PermissionGroupPermissionEntity> findByGroupIdIn(Collection<Long> groupIds);

    void deleteByGroupId(Long groupId);
}
