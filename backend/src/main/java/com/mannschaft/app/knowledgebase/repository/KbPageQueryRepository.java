package com.mannschaft.app.knowledgebase.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ナレッジベースページクエリリポジトリ。
 * JdbcTemplate を使用した複雑なクエリを担当する。
 */
@Repository
public class KbPageQueryRepository {

    private static final String LIKE_ESCAPE = "\\";

    private final JdbcTemplate jdbcTemplate;

    public KbPageQueryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 指定パスプレフィックス配下の全子孫ページを取得する。
     * ページ移動・削除時の子孫一括処理に使用する。
     *
     * @param pathPrefix 対象パスのプレフィックス（例: /1/5/）
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @return 子孫ページのリスト
     */
    public List<Long> findIdsByPathPrefixAndScope(String pathPrefix, String scopeType, Long scopeId) {
        String sql = """
                SELECT id FROM kb_pages
                WHERE scope_type = ?
                  AND scope_id = ?
                  AND path LIKE ?
                  AND deleted_at IS NULL
                ORDER BY path ASC
                """;
        return jdbcTemplate.queryForList(sql, Long.class, scopeType, scopeId, pathPrefix + "%");
    }

    /**
     * スラッグの重複チェックを行う。
     * 同一スコープ内でのスラッグ一意性を確認する（自分自身は除外）。
     *
     * @param slug      確認するスラッグ
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param excludeId 除外するページID（更新時に自分自身を除くため）
     * @return 重複する場合は true
     */
    public boolean existsBySlugAndScope(String slug, String scopeType, Long scopeId, Long excludeId) {
        String sql = """
                SELECT COUNT(*) FROM kb_pages
                WHERE scope_type = ?
                  AND scope_id = ?
                  AND slug = ?
                  AND deleted_at IS NULL
                  AND id != ?
                """;
        Long count = jdbcTemplate.queryForObject(sql, Long.class, scopeType, scopeId, slug, excludeId == null ? -1L : excludeId);
        return count != null && count > 0;
    }

    /**
     * slug の候補と、それに連番を付けた形の使用済み slug を取得する（自動採番用）。
     *
     * @param base 候補（英小文字・数字・ハイフンだけ。LIKE の特殊文字を含まない）
     */
    public Set<String> findUsedSlugs(String base, String scopeType, Long scopeId) {
        String sql = """
                SELECT slug FROM kb_pages
                WHERE scope_type = ?
                  AND scope_id = ?
                  AND (slug = ? OR slug LIKE ?)
                  AND deleted_at IS NULL
                """;
        return new HashSet<>(jdbcTemplate.queryForList(sql, String.class, scopeType, scopeId, base, base + "-%"));
    }

    /**
     * 公開ページを題名・本文の部分一致（語ごとの AND）で検索する。
     *
     * <p>ngram の全文検索は記号と 1 文字の語を索引に持たないため、絞り込みは LIKE で行い、FULLTEXT INDEX (ft_kbp_search) は
     * 並び順（関連度）だけに使う。NATURAL LANGUAGE MODE なので検索語の記号は演算子として解釈されない。</p>
     *
     * @param keyword        関連度の計算に使う検索語
     * @param likePatterns   語ごとの LIKE パターン（エスケープ文字は {@code \\}）。1 件以上
     * @param allMembersOnly 全メンバーに公開したページだけに絞るか
     * @return ページIDのリスト（関連度の高い順、最大100件）
     */
    public List<Long> searchPublished(String keyword, List<String> likePatterns, String scopeType, Long scopeId,
                                      boolean allMembersOnly) {
        List<Object> params = new ArrayList<>(List.of(scopeType, scopeId));
        StringBuilder sql = new StringBuilder("""
                SELECT id FROM kb_pages
                WHERE scope_type = ?
                  AND scope_id = ?
                  AND deleted_at IS NULL
                  AND status = 'PUBLISHED'
                """);
        if (allMembersOnly) {
            sql.append("  AND access_level = 'ALL_MEMBERS'\n");
        }
        for (String pattern : likePatterns) {
            sql.append("  AND (title LIKE ? ESCAPE ? OR body LIKE ? ESCAPE ?)\n");
            params.addAll(List.of(pattern, LIKE_ESCAPE, pattern, LIKE_ESCAPE));
        }
        params.add(keyword);
        sql.append("ORDER BY MATCH(title, body) AGAINST(? IN NATURAL LANGUAGE MODE) DESC, updated_at DESC, id DESC\nLIMIT 100");

        return jdbcTemplate.queryForList(sql.toString(), Long.class, params.toArray());
    }
}
