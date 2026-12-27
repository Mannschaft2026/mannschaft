package com.mannschaft.app.forms.repository;

import com.mannschaft.app.forms.FormStatus;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

/**
 * フォームテンプレートリポジトリ。
 */
public interface FormTemplateRepository extends JpaRepository<FormTemplateEntity, Long> {

    /**
     * スコープ内のテンプレート一覧をページング取得する。
     */
    Page<FormTemplateEntity> findByScopeTypeAndScopeIdOrderBySortOrderAsc(
            String scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープ内のテンプレートをステータス指定でページング取得する。
     */
    Page<FormTemplateEntity> findByScopeTypeAndScopeIdAndStatusOrderBySortOrderAsc(
            String scopeType, Long scopeId, FormStatus status, Pageable pageable);

    /**
     * スコープとIDでテンプレートを取得する。
     */
    Optional<FormTemplateEntity> findByIdAndScopeTypeAndScopeId(Long id, String scopeType, Long scopeId);

    /**
     * 項目の更新と公開を直列化するため、スコープ内のテンプレート行を排他取得する。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM FormTemplateEntity t WHERE t.id = :id AND t.scopeType = :scopeType AND t.scopeId = :scopeId")
    Optional<FormTemplateEntity> findInScopeForUpdate(
            @Param("id") Long id, @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId);

    /**
     * 提出の受付と提出数の更新を直列化するため、テンプレート行を排他取得する。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM FormTemplateEntity t WHERE t.id = :id")
    Optional<FormTemplateEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * スコープ内の公開テンプレート一覧を取得する。
     */
    List<FormTemplateEntity> findByScopeTypeAndScopeIdAndStatusOrderBySortOrderAsc(
            String scopeType, Long scopeId, FormStatus status);
}
