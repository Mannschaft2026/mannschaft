package com.mannschaft.app.template.repository;

import com.mannschaft.app.template.entity.TeamTemplateEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * チームテンプレートリポジトリ。
 */
public interface TeamTemplateRepository extends JpaRepository<TeamTemplateEntity, Long> {

    Optional<TeamTemplateEntity> findBySlug(String slug);

    List<TeamTemplateEntity> findByIsActiveTrue();

    /**
     * slug の使用件数を数える。UNIQUE 制約は論理削除済みの行にも及ぶため、
     * {@code @SQLRestriction} が効かないネイティブ SQL で数える。
     */
    @Query(value = "SELECT COUNT(*) FROM team_templates WHERE slug = :slug", nativeQuery = true)
    long countBySlugIncludingDeleted(@Param("slug") String slug);
}
