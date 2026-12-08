package com.mannschaft.app.budget.controller;

import com.mannschaft.app.budget.dto.TransactionResponse;
import com.mannschaft.app.common.TeamContentCapGuard;
import com.mannschaft.app.budget.service.BudgetTransactionService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * チームスコープの予算取引コントローラー。
 * チームに紐づく取引一覧の検索・ページネーション取得APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/budget/transactions")
@RequiredArgsConstructor
public class TeamBudgetTransactionController {

    private final BudgetTransactionService budgetTransactionService;
    private final AccessControlService accessControlService;
    /** 管理者判定（user_roles のロールだけ）に親チーム上限を AND する（在籍なし・ロール残存の管理者を除く。F00 §20.4）。 */
    private final TeamContentCapGuard teamContentCapGuard;

    /**
     * チームに紐づく取引一覧を取得する。
     *
     * @param teamId チームID
     * @param fiscalYearId 会計年度ID
     * @param pageable ページネーション情報
     * @return 取引一覧（ページネーション付き）
     */
    @GetMapping
    public PagedResponse<TransactionResponse> list(
            @PathVariable Long teamId,
            @RequestParam Long fiscalYearId,
            Pageable pageable) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        teamContentCapGuard.requireWithinCap(userId, teamId);
        // 会計年度が属する実スコープの判定は listByScope（門）が行う（URL のチームだけで判定して ID で引かない）
        return budgetTransactionService.listByScope(fiscalYearId, pageable);
    }
}
