package com.mannschaft.app.onboarding.repository;

import com.mannschaft.app.onboarding.OnboardingTemplateStatus;
import com.mannschaft.app.onboarding.entity.OnboardingTemplateEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * オンボーディングテンプレートリポジトリ。
 */
public interface OnboardingTemplateRepository extends JpaRepository<OnboardingTemplateEntity, Long> {

    /**
     * スコープとステータスでテンプレートを取得する。
     */
    List<OnboardingTemplateEntity> findByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, OnboardingTemplateStatus status);

    /**
     * スコープで論理削除されていないテンプレートを取得する。
     */
    List<OnboardingTemplateEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNull(String scopeType, Long scopeId);

    /**
     * スコープで論理削除されていないテンプレート数をカウントする。
     */
    long countByScopeTypeAndScopeIdAndDeletedAtIsNull(String scopeType, Long scopeId);

    /**
     * テンプレートを行ロック付きで取得する。編集（ステップの全置換）を直列にする。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM OnboardingTemplateEntity t WHERE t.id = :id")
    Optional<OnboardingTemplateEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * スコープのテンプレートをすべて行ロック付きで取得する。有効化を直列にし、有効なテンプレートが 2 つ並ぶのを防ぐ。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM OnboardingTemplateEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId ORDER BY t.id")
    List<OnboardingTemplateEntity> findByScopeForUpdate(@Param("scopeType") String scopeType, @Param("scopeId") Long scopeId);
}
