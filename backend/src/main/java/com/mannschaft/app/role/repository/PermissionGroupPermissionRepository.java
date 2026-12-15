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

    /** 複数グループの権限を 1 クエリで取得する（権限グループ一覧の N+1 回避。CMP-261211-1354）。 */
    List<PermissionGroupPermissionEntity> findByGroupIdIn(Collection<Long> groupIds);

    void deleteByGroupId(Long groupId);
}
