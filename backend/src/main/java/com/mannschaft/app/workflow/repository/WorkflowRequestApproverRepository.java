package com.mannschaft.app.workflow.repository;

import com.mannschaft.app.workflow.ApproverDecision;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ワークフロー申請承認者リポジトリ。
 */
public interface WorkflowRequestApproverRepository extends JpaRepository<WorkflowRequestApproverEntity, Long> {

    /**
     * ステップIDで承認者一覧を取得する。
     */
    List<WorkflowRequestApproverEntity> findByRequestStepId(Long requestStepId);

    /**
     * ステップIDとユーザーIDで承認者を取得する。
     */
    Optional<WorkflowRequestApproverEntity> findByRequestStepIdAndApproverUserId(
            Long requestStepId, Long approverUserId);

    /**
     * ステップIDと判断で承認者数を取得する。
     */
    long countByRequestStepIdAndDecision(Long requestStepId, ApproverDecision decision);

    /**
     * ステップIDで承認者数を取得する。
     */
    long countByRequestStepId(Long requestStepId);

    /**
     * 複数のステップの承認者を一括で取得する（登録順。一覧の応答の組み立て用）。
     */
    List<WorkflowRequestApproverEntity> findByRequestStepIdInOrderByIdAsc(Collection<Long> requestStepIds);

    /**
     * 申請のどれかのステップに、この利用者が承認者として登録されているか（ステップの状態・判断の有無は問わない）。
     */
    @Query("select count(a) > 0 from WorkflowRequestApproverEntity a, WorkflowRequestStepEntity s "
            + "where s.id = a.requestStepId and s.requestId = :requestId and a.approverUserId = :userId")
    boolean existsApproverOfRequest(@Param("requestId") Long requestId, @Param("userId") Long userId);
}
