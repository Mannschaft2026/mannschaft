package com.mannschaft.app.workflow.repository;

import com.mannschaft.app.workflow.entity.WorkflowTemplateStepEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

/**
 * ワークフローテンプレートステップリポジトリ。
 */
public interface WorkflowTemplateStepRepository extends JpaRepository<WorkflowTemplateStepEntity, Long> {

    /**
     * テンプレートIDでステップ一覧をステップ順に取得する。
     */
    List<WorkflowTemplateStepEntity> findByTemplateIdOrderByStepOrderAsc(Long templateId);

    /**
     * テンプレートIDで全ステップを削除する。
     */
    void deleteByTemplateId(Long templateId);

    /**
     * 複数のテンプレートのステップを一括で取得する。
     */
    List<WorkflowTemplateStepEntity> findByTemplateIdIn(Collection<Long> templateIds);
}
