package com.mannschaft.app.workflow.repository;

import com.mannschaft.app.workflow.entity.WorkflowTemplateEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ワークフローテンプレートリポジトリ。
 */
public interface WorkflowTemplateRepository extends JpaRepository<WorkflowTemplateEntity, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM WorkflowTemplateEntity t WHERE t.id = :id AND LOWER(t.scopeType) IN ('organization', 'organizations') AND t.scopeId = :organizationId")
    Optional<WorkflowTemplateEntity> lockOrganizationTemplate(@Param("id") long id,
                                                              @Param("organizationId") long organizationId);

    /**
     * スコープ内のテンプレート一覧をページング取得する。
     */
    Page<WorkflowTemplateEntity> findByScopeTypeAndScopeIdOrderBySortOrderAsc(
            String scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープ内の有効なテンプレート一覧を取得する。
     */
    List<WorkflowTemplateEntity> findByScopeTypeAndScopeIdAndIsActiveTrueOrderBySortOrderAsc(
            String scopeType, Long scopeId);

    /**
     * IDとスコープでテンプレートを取得する。
     */
    Optional<WorkflowTemplateEntity> findByIdAndScopeTypeAndScopeId(
            Long id, String scopeType, Long scopeId);

    /**
     * 指定したテンプレートのうち、承認に電子印鑑が要るものの ID を返す。<b>論理削除済みも含む</b>
     * （提出後にテンプレートを論理削除しても進行中の申請は処理を続けられる。F05.6 §3。エンティティの
     * {@code @SQLRestriction} は論理削除済みを除くため native で引く）。
     */
    @Query(value = "SELECT CAST(t.id AS SIGNED) FROM workflow_templates t "
            + "WHERE t.id IN (:ids) AND t.is_seal_required = TRUE", nativeQuery = true)
    List<Long> findSealRequiredIdsIncludingDeleted(@Param("ids") Collection<Long> ids);
}
