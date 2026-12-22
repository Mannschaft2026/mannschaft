package com.mannschaft.app.membership.repository;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MemberPositionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 役職割当 Repository。
 *
 * <p>F00.5 メンバーシップ基盤再設計で導入。</p>
 *
 * <p>設計書: docs/features/F00.5_membership_basis.md §5.2 / §7.4</p>
 */
public interface MemberPositionRepository extends JpaRepository<MemberPositionEntity, Long> {

    /**
     * 指定 membership に紐付く現役（ended_at IS NULL）の役職割当を取得する。
     */
    @Query("SELECT mp FROM MemberPositionEntity mp " +
            "WHERE mp.membershipId = :membershipId AND mp.endedAt IS NULL " +
            "ORDER BY mp.startedAt DESC")
    List<MemberPositionEntity> findCurrentByMembership(@Param("membershipId") Long membershipId);

    /**
     * 指定 position に紐付く現役（ended_at IS NULL）の役職割当を取得する。
     */
    @Query("SELECT mp FROM MemberPositionEntity mp " +
            "WHERE mp.positionId = :positionId AND mp.endedAt IS NULL " +
            "ORDER BY mp.startedAt DESC")
    List<MemberPositionEntity> findCurrentByPosition(@Param("positionId") Long positionId);

    /**
     * 非公開化フロー（CMP-261124-0159）: 指定スコープ × {@link RoleKind} の在籍中の加入期間に紐付く現役役職を一括で離任させる
     * （UPDATE 1 本・人数に比例しない）。{@code MembershipService#leave} が 1 件ずつ行う自動離任の一括版。
     * 在籍を終える UPDATE より前に呼ぶこと（在籍中の述語で対象を絞るため）。
     *
     * @return 離任させた役職割当の件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE MemberPositionEntity mp SET mp.endedAt = :now "
            + "WHERE mp.endedAt IS NULL AND mp.membershipId IN ("
            + "SELECT m.id FROM MembershipEntity m WHERE m.scopeType = :scopeType AND m.scopeId = :scopeId "
            + "AND m.roleKind = :roleKind AND m.leftAt IS NULL)")
    int endCurrentOfActiveMembershipsByScopeAndRoleKind(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("roleKind") RoleKind roleKind,
            @Param("now") LocalDateTime now);

    /**
     * 非公開化フロー（CMP-261124-0159）: 指定の加入期間に紐付く現役役職を一括で離任させる（UPDATE 1 本）。
     *
     * @return 離任させた役職割当の件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE MemberPositionEntity mp SET mp.endedAt = :now WHERE mp.endedAt IS NULL AND mp.membershipId IN :ids")
    int endCurrentByMembershipIds(@Param("ids") java.util.Collection<Long> ids, @Param("now") LocalDateTime now);
}
