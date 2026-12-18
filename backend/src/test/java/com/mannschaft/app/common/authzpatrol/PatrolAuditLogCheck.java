package com.mannschaft.app.common.authzpatrol;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * 書き込み系の巡回の前後で、監査ログ（{@code audit_logs}）の変化のうち<b>巡回由来の行の増加</b>だけを数えずに、それ以外を検出する
 * （戦役 CMP-261216-0851 第2段・短縮隊。行数比較から丸ごと外していたのを絞った）。
 *
 * <p>拒否された要求も監査を残す（例: 予定の活動同期プレビューを別テナント管理者が叩くと 2 行）ので、監査ログの増加そのものは
 * 状態変化ではない。巡回由来の行 = 開始時点の最大 ID より後で、記録者（{@code user_id}）が巡回の利用者か無しの行。検出するのは
 * ①開始時点からある監査ログの変化（UPDATE・削除。行数と全列の要約 {@link PatrolStateGuard#digestOf} で比べる）と
 * ②巡回の利用者以外を記録者とする行の増加。</p>
 */
record PatrolAuditLogCheck(long maxId, String oldDigest) {

    static final String TABLE = "audit_logs";

    /** 開始時点を記録する。 */
    static PatrolAuditLogCheck start(JdbcTemplate jdbc) {
        long max = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM " + TABLE, Long.class);
        return new PatrolAuditLogCheck(max, PatrolStateGuard.digestOf(jdbc, TABLE, "id <= " + max));
    }

    /** 巡回由来の行の増加以外の変化（無ければ空）。 */
    List<String> problems(JdbcTemplate jdbc, PatrolScope scope) {
        List<String> out = new ArrayList<>();
        String now = PatrolStateGuard.digestOf(jdbc, TABLE, "id <= " + maxId);
        if (!now.equals(oldDigest)) {
            out.add("書き込み系の巡回の開始時点からある監査ログが変わった（UPDATE・削除。要約 " + oldDigest + " → " + now + "）");
        }
        Long foreign = jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE + " WHERE id > ? AND user_id IS NOT NULL"
                + (scope.users().isEmpty() ? "" : " AND user_id NOT IN (" + scope.usersCsv() + ")"), Long.class, maxId);
        if (foreign != null && foreign > 0) {
            out.add("書き込み系の巡回で、巡回の利用者以外を記録者とする監査ログが " + foreign + " 行増えた");
        }
        return out;
    }
}
