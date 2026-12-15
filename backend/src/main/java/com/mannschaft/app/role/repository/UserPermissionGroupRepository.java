package com.mannschaft.app.role.repository;

import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ユーザー−パーミッショングループ割当リポジトリ。
 */
public interface UserPermissionGroupRepository extends JpaRepository<UserPermissionGroupEntity, Long> {

    Optional<UserPermissionGroupEntity> findByUserIdAndGroupId(Long userId, Long groupId);

    List<UserPermissionGroupEntity> findByUserId(Long userId);

    /** 指定ユーザーが指定グループ群のいずれかに割り当てられているか（CMP-261211-1354: 割当持ちメンバーの操作の判定）。 */
    boolean existsByUserIdAndGroupIdIn(Long userId, Collection<Long> groupIds);

    /** 複数ユーザーの割当を 1 クエリで取得する（メンバー一覧の permission_groups 用。N+1 回避）。 */
    List<UserPermissionGroupEntity> findByUserIdIn(java.util.Collection<Long> userIds);

    void deleteByUserIdAndGroupIdIn(Long userId, List<Long> groupIds);

    void deleteByGroupId(Long groupId);

    @Query("select u.userId from UserPermissionGroupEntity u where u.groupId in :groupIds")
    List<Long> findUserIdsByGroupIdIn(@Param("groupIds") List<Long> groupIds);

    /**
     * 非公開化フロー（CMP-261124-0159）: 指定グループ群に対する指定ユーザー群の割当を一括で削除する（DELETE 1 本）。
     * {@code RolePermissionCleanupService#removeMismatched}（離脱した 1 人ぶん）の一括版。
     *
     * @return 削除した割当の件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM UserPermissionGroupEntity u WHERE u.groupId IN :groupIds AND u.userId IN :userIds")
    int deleteByGroupIdInAndUserIdIn(@Param("groupIds") Collection<Long> groupIds,
                                     @Param("userIds") Collection<Long> userIds);
}
