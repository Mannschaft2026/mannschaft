package com.mannschaft.app.translation.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 翻訳コンテンツ・クエリリポジトリ（JdbcTemplate使用）。
 * 集計・原文更新検知など、JPA派生クエリでは表現しにくい処理を担う。
 */
@Repository
@RequiredArgsConstructor
public class ContentTranslationQueryRepository {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 原文が更新されたと判断される翻訳コンテンツのIDリストを返す。
     * source_updated_at が現在の原文 updated_at と一致しないレコードを対象とする。
     *
     * @param sourceType              原文種別
     * @param sourceId                原文ID
     * @param currentSourceUpdatedAt  現在の原文 updated_at（文字列形式 "yyyy-MM-dd HH:mm:ss"）
     * @return 対象翻訳コンテンツIDのリスト
     */
    public List<Long> findNeedsUpdateBySourceTypeAndSourceId(
            String sourceType, Long sourceId, String currentSourceUpdatedAt) {
        String sql = """
                SELECT id
                FROM content_translations
                WHERE source_type = ?
                  AND source_id = ?
                  AND source_updated_at != ?
                  AND deleted_at IS NULL
                """;
        return jdbcTemplate.queryForList(sql, Long.class, sourceType, sourceId, currentSourceUpdatedAt);
    }

    /**
     * PUBLISHED ステータスかつ原文が更新されている翻訳コンテンツのIDリストを返す。
     * バッチによる日次リカバリチェックで使用する。
     * content_translations.source_updated_at と原文テーブルの updated_at を比較するために
     * 原文種別ごとのテーブル（blog_posts / kb_pages）とJOINする。
     *
     * @return 要更新と判断される翻訳コンテンツIDのリスト
     */
    public java.util.List<Long> findPublishedTranslationsOlderThanSourceUpdatedAt() {
        // blog_posts の更新分
        String sqlBlog = """
                SELECT ct.id
                FROM content_translations ct
                INNER JOIN blog_posts bp ON bp.id = ct.source_id
                WHERE ct.status = 'PUBLISHED'
                  AND ct.source_type IN ('BLOG_POST', 'ANNOUNCEMENT')
                  AND ct.deleted_at IS NULL
                  AND TIMESTAMPDIFF(SECOND, ct.source_updated_at, bp.updated_at) > 1
                """;
        // kb_pages の更新分
        String sqlKb = """
                SELECT ct.id
                FROM content_translations ct
                INNER JOIN kb_pages kp ON kp.id = ct.source_id
                WHERE ct.status = 'PUBLISHED'
                  AND ct.source_type = 'KNOWLEDGE_BASE'
                  AND ct.deleted_at IS NULL
                  AND TIMESTAMPDIFF(SECOND, ct.source_updated_at, kp.updated_at) > 1
                """;
        java.util.List<Long> result = new java.util.ArrayList<>();
        result.addAll(jdbcTemplate.queryForList(sqlBlog, Long.class));
        result.addAll(jdbcTemplate.queryForList(sqlKb, Long.class));
        return result;
    }

    /**
     * スコープ内の翻訳コンテンツをステータス別に集計する（ダッシュボード用）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return ステータス文字列をキー、件数を値とするMap
     */
    public Map<String, Long> countByStatusGrouped(String scopeType, Long scopeId) {
        return countByStatusGrouped(scopeType, scopeId, List.of());
    }

    /**
     * {@link #countByStatusGrouped(String, Long)} から、指定の原文種別（閉鎖中の範囲外。ナレッジベース等）を除いて集計する
     * （陣 A3-5b）。空なら除外しない。
     *
     * @param excludedSourceTypes 除外する原文種別（正規化済み: 大文字・アンダースコア）
     */
    public Map<String, Long> countByStatusGrouped(String scopeType, Long scopeId, List<String> excludedSourceTypes) {
        StringBuilder sql = new StringBuilder("""
                SELECT status, COUNT(*) AS cnt
                FROM content_translations
                WHERE scope_type = ?
                  AND scope_id = ?
                  AND deleted_at IS NULL
                """);
        List<Object> args = new java.util.ArrayList<>(List.of(scopeType, scopeId));
        if (!excludedSourceTypes.isEmpty()) {
            // 保存値の表記揺れ（小文字・ハイフン・前後空白）も除外できるよう、ExtendedScopeTypeGuard#normalize と同じ正規化で比べる
            sql.append("  AND UPPER(REPLACE(TRIM(source_type), '-', '_')) NOT IN (")
                    .append(String.join(",", java.util.Collections.nCopies(excludedSourceTypes.size(), "?")))
                    .append(")\n");
            args.addAll(excludedSourceTypes);
        }
        sql.append("GROUP BY status");
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), args.toArray());
        Map<String, Long> result = new HashMap<>();
        for (Map<String, Object> row : rows) {
            String status = (String) row.get("status");
            Long count = ((Number) row.get("cnt")).longValue();
            result.put(status, count);
        }
        return result;
    }
}
