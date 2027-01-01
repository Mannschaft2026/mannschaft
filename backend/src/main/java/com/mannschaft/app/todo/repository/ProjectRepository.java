package com.mannschaft.app.todo.repository;

import com.mannschaft.app.todo.ProjectStatus;
import com.mannschaft.app.todo.ProjectVisibility;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.Optional;

/**
 * プロジェクトリポジトリ。
 */
public interface ProjectRepository extends JpaRepository<ProjectEntity, Long> {

    /**
     * スコープ別・ステータス別のプロジェクト一覧を、見られる公開範囲だけに絞って取得する（論理削除除外）。
     * 件数にも見られないものを含めないため、取得後に間引かず検索条件に入れる。
     */
    Page<ProjectEntity> findByScopeTypeAndScopeIdAndStatusAndVisibilityInAndDeletedAtIsNull(
            TodoScopeType scopeType, Long scopeId, ProjectStatus status, Collection<ProjectVisibility> visibilities,
            Pageable pageable);

    /**
     * 複数のチーム・組織のプロジェクトのうち見られるものを、1 クエリでまとめて取得する（論理削除除外。
     * マイページの集約用）。正式メンバー以上の所は全件、サポーターの所は指定した公開範囲だけ。
     *
     * @param regularScopeIds       全件を見られるスコープ（空でもよい）
     * @param supporterScopeIds     一部の公開範囲だけを見られるスコープ（空でもよい）
     * @param supporterVisibilities サポーターが見られる公開範囲
     */
    @Query("""
            SELECT p FROM ProjectEntity p
            WHERE p.scopeType = :scopeType AND p.status = :status AND p.deletedAt IS NULL
              AND (p.scopeId IN :regularScopeIds
                   OR (p.scopeId IN :supporterScopeIds AND p.visibility IN :supporterVisibilities))
            """)
    Page<ProjectEntity> findViewableAcrossScopes(
            @Param("scopeType") TodoScopeType scopeType,
            @Param("status") ProjectStatus status,
            @Param("regularScopeIds") Collection<Long> regularScopeIds,
            @Param("supporterScopeIds") Collection<Long> supporterScopeIds,
            @Param("supporterVisibilities") Collection<ProjectVisibility> supporterVisibilities,
            Pageable pageable);

    /**
     * IDで論理削除されていないプロジェクトを取得する。
     */
    Optional<ProjectEntity> findByIdAndDeletedAtIsNull(Long id);

    /**
     * スコープ内のACTIVEプロジェクト数を取得する（上限チェック用）。
     */
    long countByScopeTypeAndScopeIdAndStatusAndDeletedAtIsNull(
            TodoScopeType scopeType, Long scopeId, ProjectStatus status);

    /**
     * スコープ内の同名プロジェクト存在チェック（論理削除除外）。
     */
    boolean existsByScopeTypeAndScopeIdAndTitleAndDeletedAtIsNull(
            TodoScopeType scopeType, Long scopeId, String title);

    /**
     * プロジェクトの進捗率を再計算する。
     * 紐付くTODOの完了率から total_todos / completed_todos / progress_rate を単一の原子的UPDATEで算出する。
     *
     * @param projectId プロジェクトID
     */
    @Modifying
    @Query(value = """
            UPDATE projects SET
              total_todos = (SELECT COUNT(*) FROM todos WHERE project_id = :id AND deleted_at IS NULL),
              completed_todos = (SELECT COUNT(*) FROM todos WHERE project_id = :id AND status = 'COMPLETED' AND deleted_at IS NULL),
              progress_rate = IFNULL(
                (SELECT COUNT(*) FROM todos WHERE project_id = :id AND status = 'COMPLETED' AND deleted_at IS NULL)
                * 100.0
                / NULLIF((SELECT COUNT(*) FROM todos WHERE project_id = :id AND deleted_at IS NULL), 0),
                0
              ),
              updated_at = NOW()
            WHERE id = :id
            """, nativeQuery = true)
    void recalculateProgress(@Param("id") Long projectId);
}
