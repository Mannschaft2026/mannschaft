package com.mannschaft.app.service.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.service.ServiceRecordStatus;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import org.springframework.data.jpa.domain.Specification;

/**
 * 閲覧者がチームのサービス記録のうちどこまで見えるか（F07.1 §5「メンバー閲覧制限」の唯一の定義）。
 *
 * <p>管理者（書き込みと同じ判定 {@link ScopeContentAccessGate#isScopeAdminOrAbove}）は全件。それ以外は、ダッシュボード共有
 * （{@code is_dashboard_enabled}）が有効なチームの、本人の確定済みの記録だけ。設定行が無いチームは共有が無効とみなす。
 * SYSTEM_ADMIN を特別扱いしない。</p>
 *
 * <p>チームに入れるかの判定（{@link ScopeContentAccessGate#checkScopeContentAccess}）は含まない。呼び出し側が先に行う。</p>
 */
record ServiceRecordViewScope(Reach reach, Long actorUserId) {

    enum Reach {
        /** 全件（管理者）。 */
        ALL,
        /** 本人の確定済みの記録だけ。 */
        OWN_CONFIRMED,
        /** 何も見えない（共有が無効）。 */
        NONE
    }

    static ServiceRecordViewScope resolve(ScopeContentAccessGate gate, ServiceRecordSettingsRepository settingsRepository,
                                          Long actorUserId, Long teamId) {
        if (gate.isScopeAdminOrAbove(actorUserId, teamId, "TEAM")) {
            return new ServiceRecordViewScope(Reach.ALL, actorUserId);
        }
        boolean shared = settingsRepository.findByTeamId(teamId)
                .map(settings -> Boolean.TRUE.equals(settings.getIsDashboardEnabled()))
                .orElse(false);
        return new ServiceRecordViewScope(shared ? Reach.OWN_CONFIRMED : Reach.NONE, actorUserId);
    }

    /** この記録が見えるか。 */
    boolean canView(ServiceRecordEntity record) {
        return switch (reach) {
            case ALL -> true;
            case OWN_CONFIRMED -> actorUserId.equals(record.getMemberUserId())
                    && record.getStatus() == ServiceRecordStatus.CONFIRMED;
            case NONE -> false;
        };
    }

    /** 対象者 {@code memberUserId} の記録が 1 件でも見えうるか。 */
    boolean canViewMember(Long memberUserId) {
        return switch (reach) {
            case ALL -> true;
            case OWN_CONFIRMED -> actorUserId.equals(memberUserId);
            case NONE -> false;
        };
    }

    /** {@link #canView} と同じ条件の検索条件（件数も絞り込み後にするため DB 側で絞る）。 */
    Specification<ServiceRecordEntity> toSpecification() {
        return (root, query, cb) -> switch (reach) {
            case ALL -> cb.conjunction();
            case OWN_CONFIRMED -> cb.and(cb.equal(root.get("memberUserId"), actorUserId),
                    cb.equal(root.get("status"), ServiceRecordStatus.CONFIRMED));
            case NONE -> cb.disjunction();
        };
    }
}
