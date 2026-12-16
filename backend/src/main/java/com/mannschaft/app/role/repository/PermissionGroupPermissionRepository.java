package com.mannschaft.app.role.repository;

import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * パーミッショングループ−パーミッション関連リポジトリ。
 */
public interface PermissionGroupPermissionRepository extends JpaRepository<PermissionGroupPermissionEntity, Long> {

    List<PermissionGroupPermissionEntity> findByGroupId(Long groupId);

    /** 複数グループの権限を 1 クエリで取得する（権限グループ一覧の N+1 回避。CMP-261211-1354）。 */
    List<PermissionGroupPermissionEntity> findByGroupIdIn(Collection<Long> groupIds);

    /**
     * 指定グループのうち、要求先スコープ（teamId または organizationId。もう一方は null）に属する未削除のグループの
     * 権限だけを 1 クエリで取得する。他スコープのグループ ID は結果に混ざらない（割当拒否の課金監査で、他テナントの
     * グループ構成を要求先スコープの監査に残さないため。CMP-261211-1354）。
     */
    @Query("select pgp from PermissionGroupPermissionEntity pgp where pgp.groupId in ("
            + "select g.id from PermissionGroupEntity g where g.id in :groupIds "
            + "and (g.teamId = :teamId or g.organizationId = :organizationId))")
    List<PermissionGroupPermissionEntity> findByGroupIdInAndScope(
            @Param("groupIds") Collection<Long> groupIds,
            @Param("teamId") Long teamId,
            @Param("organizationId") Long organizationId);

    void deleteByGroupId(Long groupId);
}
