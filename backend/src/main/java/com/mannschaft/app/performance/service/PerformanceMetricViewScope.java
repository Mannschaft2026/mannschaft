package com.mannschaft.app.performance.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;

import java.util.List;

/**
 * 閲覧者がチームの指標・成績のうちどれを見られるか（F07.2「データ公開制御」の唯一の定義）。
 *
 * <p>管理者（{@link ScopeContentAccessGate#isScopeAdminOrAbove}。副管理者を含む）は全指標・全員の記録。それ以外は
 * メンバー公開（{@code is_visible_to_members}）の指標と、自分の記録だけ。ただしメンバー別成績で本人を指定したときは、
 * 非公開の指標の自分の記録も見られる（{@link #canViewRecordsOf} を通したうえで指標を絞らない）。
 * SYSTEM_ADMIN を特別扱いしない。チーム統計の集計・ランキングは指標の公開だけで絞り、人では絞らない。</p>
 *
 * <p>チームに入れるかの判定（{@link ScopeContentAccessGate#checkRegularMemberContentAccess}）は含まない。
 * 呼び出し側が先に行う。</p>
 *
 * @param isAdmin      閲覧者がチームの管理者か
 * @param viewerUserId 閲覧者の利用者 ID
 */
public record PerformanceMetricViewScope(boolean isAdmin, Long viewerUserId) {

    private static final String SCOPE_TEAM = "TEAM";

    /** チームの指標・記録を見る人としての範囲。 */
    public static PerformanceMetricViewScope resolve(ScopeContentAccessGate gate, Long actorUserId, Long teamId) {
        return new PerformanceMetricViewScope(gate.isScopeAdminOrAbove(actorUserId, teamId, SCOPE_TEAM), actorUserId);
    }

    /** この利用者の記録を見られるか。 */
    boolean canViewRecordsOf(Long userId) {
        return isAdmin || viewerUserId.equals(userId);
    }

    /** この指標の記録・集計が見えるか。 */
    boolean canView(PerformanceMetricEntity metric) {
        return isAdmin || Boolean.TRUE.equals(metric.getIsVisibleToMembers());
    }

    /** この指標の定義が見えるか。非公開でも自己記録できる指標は、本人が記録を入力するために定義が要る。 */
    boolean canViewDefinition(PerformanceMetricEntity metric) {
        return canView(metric) || Boolean.TRUE.equals(metric.getIsSelfRecordable());
    }

    /** 記録・集計が見える指標だけに絞る。 */
    List<PerformanceMetricEntity> filter(List<PerformanceMetricEntity> metrics) {
        return metrics.stream().filter(this::canView).toList();
    }
}
