package com.mannschaft.app.knowledgebase.repository;

import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ナレッジベースページリポジトリ。
 */
public interface KbPageRepository extends JpaRepository<KbPageEntity, Long> {

    /**
     * IDで論理削除されていないページを取得する。
     */
    Optional<KbPageEntity> findByIdAndDeletedAtIsNull(Long id);

    /**
     * スコープ内の全ページをパス昇順で取得する（ツリー取得用）。
     */
    List<KbPageEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderByPathAsc(String scopeType, Long scopeId);

    /**
     * IDで論理削除されていないページの存在確認をする。
     */
    boolean existsByIdAndDeletedAtIsNull(Long id);

    /** 同じスコープの、論理削除されていないページを取得する。 */
    Optional<KbPageEntity> findByIdAndScopeTypeAndScopeIdAndDeletedAtIsNull(Long id, String scopeType, Long scopeId);

    /** 指定した ID のページが指定スコープ以外にある件数。論理削除済みも数える（@SQLRestriction を避けるためネイティブ）。 */
    @Query(value = "SELECT COUNT(*) FROM kb_pages WHERE id = :id AND (scope_type <> :scopeType OR scope_id <> :scopeId)",
            nativeQuery = true)
    long countInOtherScope(@Param("id") Long id, @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId);

    /** 指定した ID の並びのままページを取得する（論理削除済み・不在は除く）。 */
    default List<KbPageEntity> findAllInOrder(List<Long> ids) {
        Map<Long, KbPageEntity> pages = findAllById(ids).stream()
                .collect(Collectors.toMap(KbPageEntity::getId, Function.identity()));
        return ids.stream().map(pages::get).filter(Objects::nonNull).toList();
    }

    /**
     * 閲覧数を 1 加算する。閲覧は内容の更新ではないので version を動かさず、列の ON UPDATE CURRENT_TIMESTAMP で
     * updated_at が進まないよう同じ値を明示する（動くと、編集中の人の保存が 409 になる）。
     */
    @Modifying
    @Query("UPDATE KbPageEntity p SET p.viewCount = p.viewCount + 1, p.updatedAt = p.updatedAt WHERE p.id = :id")
    void incrementViewCount(@Param("id") Long id);
}
