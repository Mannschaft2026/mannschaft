package com.mannschaft.app.signage.repository;

import com.mannschaft.app.signage.entity.SignageScreenEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * デジタルサイネージ 画面リポジトリ。
 */
public interface SignageScreenRepository extends JpaRepository<SignageScreenEntity, Long> {

    /**
     * スコープに紐づくアクティブな画面一覧（未削除）を取得する。
     */
    List<SignageScreenEntity> findByScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(String scopeType, Long scopeId);

    /**
     * IDで画面を取得する（未削除）。
     */
    Optional<SignageScreenEntity> findByIdAndDeletedAtIsNull(Long id);

    /**
     * 論理削除済みを含めて、画面の所属スコープだけを引く（ネイティブ。{@code @SQLRestriction} を通さない）。
     *
     * <p>トークン利用時の親チーム上限の確認用。削除済み画面に失効漏れのトークンが残っていても、
     * 無効トークンと同一応答にするため（CMP-261124-0159・F00 §20.5.3）。</p>
     */
    @org.springframework.data.jpa.repository.Query(
            value = "SELECT scope_type AS scopeType, scope_id AS scopeId FROM signage_screens WHERE id = :id",
            nativeQuery = true)
    Optional<ScreenScopeView> findScopeIncludingDeletedById(@org.springframework.data.repository.query.Param("id") Long id);

    /** {@link #findScopeIncludingDeletedById} の投影。 */
    interface ScreenScopeView {
        String getScopeType();

        Long getScopeId();
    }
}
