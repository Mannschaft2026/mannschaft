package com.mannschaft.app.common.storage.quota.repository;

import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * F13 ストレージプランのリポジトリ。
 */
public interface StoragePlanRepository extends JpaRepository<StoragePlanEntity, Long> {

    /**
     * 指定 scope_level のデフォルトプランを取得する（{@code is_default = TRUE} かつ未削除）。
     */
    Optional<StoragePlanEntity> findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull(String scopeLevel);

    /** 論理削除を除く全プラン（運営の一覧用）。 */
    List<StoragePlanEntity> findAllByOrderByScopeLevelAscSortOrderAscIdAsc();

    /** 編集するプランを行ロックして読む（論理削除済みは返らない）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM StoragePlanEntity p WHERE p.id = :id")
    Optional<StoragePlanEntity> findForUpdate(@Param("id") Long id);
}
