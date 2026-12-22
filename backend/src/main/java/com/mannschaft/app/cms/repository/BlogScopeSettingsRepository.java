package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.entity.BlogScopeSettingsEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * チーム／組織ごとのブログ設定のリポジトリ（CMP-261207-0833）。
 */
public interface BlogScopeSettingsRepository extends JpaRepository<BlogScopeSettingsEntity, UUID> {

    Optional<BlogScopeSettingsEntity> findByTeamId(Long teamId);

    Optional<BlogScopeSettingsEntity> findByOrganizationId(Long organizationId);
}
