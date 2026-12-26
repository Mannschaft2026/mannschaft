package com.mannschaft.app.incident.repository;

import com.mannschaft.app.incident.entity.IncidentCategoryEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * インシデントカテゴリリポジトリ。
 */
public interface IncidentCategoryRepository extends JpaRepository<IncidentCategoryEntity, Long> {

    /**
     * スコープに紐づく有効カテゴリ（未削除・有効）を取得する。
     */
    List<IncidentCategoryEntity> findByScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(
            String scopeType, Long scopeId);

    /**
     * スコープに紐づく未削除カテゴリを、無効なものも含めて取得する。
     */
    List<IncidentCategoryEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNull(String scopeType, Long scopeId);

    /**
     * 報告・定期メンテナンスに指定できるカテゴリ（同じスコープ・未削除・有効）を取得する。
     * 他スコープ・削除済み・無効・不在はすべて空で、呼び出し側は区別できない（存在秘匿）。
     */
    Optional<IncidentCategoryEntity> findByIdAndScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(
            Long id, String scopeType, Long scopeId);
}
