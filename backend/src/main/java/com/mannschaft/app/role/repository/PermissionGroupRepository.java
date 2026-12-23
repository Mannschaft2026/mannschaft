package com.mannschaft.app.role.repository;

import com.mannschaft.app.role.entity.PermissionGroupEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * パーミッショングループリポジトリ。
 */
public interface PermissionGroupRepository extends JpaRepository<PermissionGroupEntity, Long> {

    List<PermissionGroupEntity> findByTeamId(Long teamId);

    List<PermissionGroupEntity> findByOrganizationId(Long organizationId);

    /**
     * スコープの権限グループ ID だけを返す（Entity を永続化コンテキストへ載せない）。
     * 割当はこの後でグループ行を {@link #findByIdInForUpdateOrderByIdAsc} でロックして対象ロールを確かめるため、
     * 先に Entity を読み込むと、ロックのクエリが最新の行を返しても管理中の古い Entity が使われる（陣 A4-7 T3a）。
     */
    @Query("select g.id from PermissionGroupEntity g where g.teamId = :teamId")
    List<Long> findIdsByTeamId(@Param("teamId") Long teamId);

    /** {@link #findIdsByTeamId} の組織版。 */
    @Query("select g.id from PermissionGroupEntity g where g.organizationId = :organizationId")
    List<Long> findIdsByOrganizationId(@Param("organizationId") Long organizationId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from PermissionGroupEntity g where g.id = :id")
    Optional<PermissionGroupEntity> findByIdForUpdate(@Param("id") Long id);

    /** 複数groupを常にID昇順でロックし、mutation間のdeadlockを避ける。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from PermissionGroupEntity g where g.id in :ids order by g.id asc")
    List<PermissionGroupEntity> findByIdInForUpdateOrderByIdAsc(@Param("ids") List<Long> ids);
}
