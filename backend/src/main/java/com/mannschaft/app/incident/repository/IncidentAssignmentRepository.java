package com.mannschaft.app.incident.repository;

import com.mannschaft.app.incident.entity.IncidentAssignmentEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * インシデント担当者リポジトリ。
 */
public interface IncidentAssignmentRepository extends JpaRepository<IncidentAssignmentEntity, Long> {

    /**
     * インシデント ID に紐づく担当者一覧を取得する。
     */
    List<IncidentAssignmentEntity> findByIncidentId(Long incidentId);

    /**
     * インシデント ID とユーザー ID で担当者を取得する。
     */
    Optional<IncidentAssignmentEntity> findByIncidentIdAndUserId(Long incidentId, Long userId);

    /**
     * インシデントの担当者を種別で絞り、割当順（ID の昇順）で取得する。
     */
    List<IncidentAssignmentEntity> findByIncidentIdAndAssigneeTypeOrderByIdAsc(Long incidentId, String assigneeType);

    /** USER 担当として割り当てられているかを返す。外部業者レコードは可視性に使わない。 */
    boolean existsByIncidentIdAndUserIdAndAssigneeType(Long incidentId, Long userId, String assigneeType);
}
