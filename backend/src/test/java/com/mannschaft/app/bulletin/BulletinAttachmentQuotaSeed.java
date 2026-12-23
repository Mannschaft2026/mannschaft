package com.mannschaft.app.bulletin;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 添付削除の試験用に、確定（アップロード）時に作られるはずのストレージ契約行を用意する
 * （test プロファイルは Flyway 無効で既定プランが無く、削除時の使用量減算が失敗するため）。
 */
final class BulletinAttachmentQuotaSeed {

    private BulletinAttachmentQuotaSeed() {
    }

    static void ensureSubscription(JdbcTemplate jdbc, String scopeType, Long scopeId) {
        jdbc.update("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "is_default, sort_order, created_at, updated_at) "
                + "SELECT 'ATTDEL', ?, 5368709120, 5368709120, 0, 1, 0, NOW(), NOW() FROM DUAL "
                + "WHERE NOT EXISTS (SELECT 1 FROM storage_plans WHERE scope_level = ? AND is_default = 1 "
                + "AND deleted_at IS NULL)", scopeType, scopeType);
        jdbc.update("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) "
                + "SELECT ?, ?, (SELECT MIN(id) FROM storage_plans WHERE scope_level = ? AND is_default = 1 "
                + "AND deleted_at IS NULL), 1048576, 100, NOW(), NOW() FROM DUAL "
                + "WHERE NOT EXISTS (SELECT 1 FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?)",
                scopeType, scopeId, scopeType, scopeType, scopeId);
    }
}
