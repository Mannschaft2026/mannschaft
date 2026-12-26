package com.mannschaft.app.family.repository;

import com.mannschaft.app.family.entity.TeamAnniversaryEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * チーム記念日リポジトリ。
 */
public interface TeamAnniversaryRepository extends JpaRepository<TeamAnniversaryEntity, Long> {

    List<TeamAnniversaryEntity> findByTeamIdAndDeletedAtIsNullOrderByDateAsc(Long teamId);

    long countByTeamIdAndDeletedAtIsNull(Long teamId);

    Optional<TeamAnniversaryEntity> findByIdAndDeletedAtIsNull(Long id);
}
