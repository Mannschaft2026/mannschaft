package com.mannschaft.app.repairplan.controller;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.repairplan.RepairPlanErrorCode;

import java.util.Locale;

/** 修繕計画のコントローラーで使うスコープ正規化。許可値とエラーが異なる2つの契約を維持する。 */
final class RepairPlanScopeNormalizer {

    private RepairPlanScopeNormalizer() {
    }

    /**
     * 計画編集系の内部スコープを正規化する。HTTP ではモジュール Guard が先に受理範囲を判定する。
     *
     * @param raw スコープの単複形または組織の略称
     * @return {@code TEAM} または {@code ORGANIZATION}
     */
    static String normalizeScope(String raw) {
        if (raw == null) {
            throw new BusinessException(RepairPlanErrorCode.INVALID_SCOPE);
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        if (upper.equals("TEAM") || upper.equals("TEAMS")) {
            return "TEAM";
        }
        if (upper.equals("ORGANIZATION") || upper.equals("ORGANIZATIONS")
                || upper.equals("ORG") || upper.equals("ORGS")) {
            return "ORGANIZATION";
        }
        throw new BusinessException(RepairPlanErrorCode.INVALID_SCOPE);
    }

    /**
     * 表示系のパスセグメントを正規化する。編集系とは別の許可値・既定ロケール・エラーを維持する。
     *
     * @param pathSegment チームまたは組織の単複形
     * @return {@code TEAM} または {@code ORGANIZATION}
     */
    static String normalizeScopePathSegment(String pathSegment) {
        if (pathSegment == null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        return switch (pathSegment.toLowerCase()) {
            case "teams", "team" -> "TEAM";
            case "organizations", "organization" -> "ORGANIZATION";
            default -> throw new BusinessException(CommonErrorCode.COMMON_001);
        };
    }
}
