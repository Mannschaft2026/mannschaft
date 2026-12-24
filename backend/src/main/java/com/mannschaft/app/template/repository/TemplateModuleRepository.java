package com.mannschaft.app.template.repository;

import com.mannschaft.app.template.entity.TemplateModuleEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

/**
 * テンプレート×モジュール紐付けリポジトリ。
 */
public interface TemplateModuleRepository extends JpaRepository<TemplateModuleEntity, Long> {

    List<TemplateModuleEntity> findByTemplateId(Long templateId);

    /** テンプレートの構成を登録順（id 昇順）で読む（陣 A4-7 T1。テンプレート適用の候補と挿入の順を一意に決める）。 */
    List<TemplateModuleEntity> findByTemplateIdOrderByIdAsc(Long templateId);

    /**
     * 複数テンプレートの構成を 1 回で取得する（テンプレート一覧の N+1 回避。陣 A4-7 T1）。
     *
     * @param templateIds テンプレート ID 群（空を渡さないこと）
     */
    List<TemplateModuleEntity> findByTemplateIdIn(Collection<Long> templateIds);
}
