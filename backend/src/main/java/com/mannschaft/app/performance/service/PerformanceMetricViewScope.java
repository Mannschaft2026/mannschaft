package com.mannschaft.app.performance.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;

import java.util.List;

/**
 * 閲覧者がチームの指標のうちどれを見られるか（F07.2「MEMBER の閲覧制限」の唯一の定義）。
 *
 * <p>管理者（{@link ScopeContentAccessGate#isScopeAdminOrAbove}）は全指標。それ以外はメンバー公開
 * （{@code is_visible_to_members}）の指標だけ。SYSTEM_ADMIN を特別扱いしない。</p>
 *
 * <p>チームに入れるかの判定（{@link ScopeContentAccessGate#checkScopeContentAccess}）は含まない。呼び出し側が先に行う。</p>
 *
 * @param includesHidden メンバー非公開の指標も見えるか
 */
public record PerformanceMetricViewScope(boolean includesHidden) {

    private static final String SCOPE_TEAM = "TEAM";

    /** チームの指標・記録を見る人としての範囲。 */
    public static PerformanceMetricViewScope resolve(ScopeContentAccessGate gate, Long actorUserId, Long teamId) {
        return new PerformanceMetricViewScope(gate.isScopeAdminOrAbove(actorUserId, teamId, SCOPE_TEAM));
    }

    /** メンバー 1 人の成績を見る人としての範囲。本人は自分の記録を非公開の指標も含めて見られる。 */
    static PerformanceMetricViewScope resolveForMember(ScopeContentAccessGate gate, Long actorUserId, Long teamId,
                                                       Long memberUserId) {
        return actorUserId.equals(memberUserId)
                ? new PerformanceMetricViewScope(true)
                : resolve(gate, actorUserId, teamId);
    }

    /** この指標の記録・集計が見えるか。 */
    boolean canView(PerformanceMetricEntity metric) {
        return includesHidden || Boolean.TRUE.equals(metric.getIsVisibleToMembers());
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
