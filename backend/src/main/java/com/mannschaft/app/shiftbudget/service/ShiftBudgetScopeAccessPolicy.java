package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * シフト予算の組織スコープの認可（実所属＋権限。CMP-260909-2152 確定設計 r12 §9・御裁定 追加4(1)）。
 *
 * <p>手動締め・締め期間一覧・締め日設定の入口は、SYSTEM_ADMIN の既存の通過挙動を維持しつつ、
 * 他組織・未所属を 403 で拒否する。組織への実所属があり、かつ当該権限（参照は {@code BUDGET_VIEW}、
 * 変更・締めは {@code BUDGET_ADMIN}）を持つ場合だけ、通常利用者を通す。
 * 認可は Facade から呼ぶ（TX 本体・段取り役はここへ到達しない。R4）。</p>
 *
 * <p>在籍の判定は共通の門 {@link ScopeContentAccessGate#canAccessScopeContent} を通す（{@code isMember} を直接呼ばない。
 * 番人 {@code ScopeContentAccessGateCoverageTest}・F00 §20.5.1）。ORGANIZATION スコープでは {@code isMember} と同じ判定。</p>
 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetScopeAccessPolicy {

    private static final String ORGANIZATION = "ORGANIZATION";

    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 参照（BUDGET_VIEW。BUDGET_ADMIN 保有者は階層上 VIEW も持つ）。SYSTEM_ADMIN の既存挙動は維持する。 */
    public void requireBudgetView(Long userId, Long organizationId) {
        if (accessControlService.isSystemAdmin(userId)) {
            return;
        }
        if (!(scopeContentAccessGate.canAccessScopeContent(userId, organizationId, ORGANIZATION)
                && accessControlService.hasPermission(userId, organizationId, ORGANIZATION, "BUDGET_VIEW"))) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED);
        }
    }

    /**
     * 組織 BUDGET_ADMIN の閲覧者か（例外を投げない表示判定。CMP-260909-2152 未計上勤務の初期値の出し分け）。
     * 所属と BUDGET_ADMIN の両方が要る（SYSTEM_ADMIN 単独は偽）。
     */
    public boolean isBudgetAdmin(Long userId, Long organizationId) {
        return scopeContentAccessGate.canAccessScopeContent(userId, organizationId, ORGANIZATION)
                && accessControlService.hasPermission(userId, organizationId, ORGANIZATION, "BUDGET_ADMIN");
    }

    /**
     * 締め後追加（ADD）の対象にできる勤務者（組織に在籍する人）だけを返す（未計上一覧の追加可否。登録時の所属検査
     * {@code MonthlyShiftBudgetCorrectionCoordinator} の {@link ScopeContentAccessGate#canAccessScopeContentWithoutExemption}
     * と同じ条件の一括版。Codex r4 P2）。
     */
    public java.util.Set<Long> filterAddableWorkers(Long organizationId, java.util.Collection<Long> userIds) {
        return scopeContentAccessGate.filterOrganizationMembersWithoutExemption(organizationId, userIds);
    }

    /** 変更・締め（BUDGET_ADMIN）。 */
    public void requireBudgetAdmin(Long userId, Long organizationId) {
        if (!(scopeContentAccessGate.canAccessScopeContent(userId, organizationId, ORGANIZATION)
                && accessControlService.hasPermission(userId, organizationId, ORGANIZATION, "BUDGET_ADMIN"))) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED);
        }
    }
}
