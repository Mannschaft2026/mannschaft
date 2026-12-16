package com.mannschaft.app.dashboard.repository;

import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.dashboard.entity.DashboardWidgetSettingEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * ダッシュボードウィジェット設定のリポジトリ。
 */
public interface DashboardWidgetSettingRepository extends JpaRepository<DashboardWidgetSettingEntity, Long> {

    /**
     * 指定ユーザー×スコープのウィジェット設定一覧を並び順で取得する。
     */
    List<DashboardWidgetSettingEntity> findByUserIdAndScopeTypeAndScopeIdOrderBySortOrder(
            Long userId, ScopeType scopeType, Long scopeId);

    /**
     * 指定ユーザー×スコープ×ウィジェットキーで1件取得する。
     */
    Optional<DashboardWidgetSettingEntity> findByUserIdAndScopeTypeAndScopeIdAndWidgetKey(
            Long userId, ScopeType scopeType, Long scopeId, String widgetKey);

    /**
     * 指定ユーザー×スコープの全設定を削除する（リセット機能用）。
     */
    @Modifying
    @Query("DELETE FROM DashboardWidgetSettingEntity e WHERE e.userId = :userId AND e.scopeType = :scopeType AND e.scopeId = :scopeId")
    void deleteByUserIdAndScopeTypeAndScopeId(
            @Param("userId") Long userId,
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId);

    /**
     * 指定ユーザー×スコープの設定のうち、指定キー以外を削除する（範囲外が閉じている間のリセット用。
     * 先行リリース 陣 A3-3: 閉鎖中に見えない範囲外ウィジェットの保存値は消さず、開けたときに復活させる）。
     */
    @Modifying
    @Query("DELETE FROM DashboardWidgetSettingEntity e WHERE e.userId = :userId AND e.scopeType = :scopeType"
            + " AND e.scopeId = :scopeId AND e.widgetKey NOT IN :keptWidgetKeys")
    void deleteByUserIdAndScopeTypeAndScopeIdExceptWidgetKeys(
            @Param("userId") Long userId,
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("keptWidgetKeys") java.util.Collection<String> keptWidgetKeys);

    /** 強匿名化専用。対象利用者の行を論理削除済みも含めて物理削除する。 */
    @Modifying
    @Query(value = "DELETE FROM dashboard_widget_settings WHERE user_id = :userId", nativeQuery = true)
    int deleteByUserId(@Param("userId") Long userId);
}
