package com.mannschaft.app.budget.controller;

import com.mannschaft.app.budget.dto.CreateFiscalYearRequest;
import com.mannschaft.app.common.TeamContentCapGuard;
import com.mannschaft.app.budget.dto.FiscalYearResponse;
import com.mannschaft.app.budget.dto.ScopedCreateFiscalYearRequest;
import com.mannschaft.app.budget.service.BudgetFiscalYearService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チームスコープの会計年度コントローラー。
 * チームに紐づく会計年度の一覧取得・作成APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/budget/fiscal-years")
@RequiredArgsConstructor
public class TeamBudgetFiscalYearController {

    private final BudgetFiscalYearService budgetFiscalYearService;
    private final AccessControlService accessControlService;
    /** 管理者判定（user_roles のロールだけ）に親チーム上限を AND する（在籍なし・ロール残存の管理者を除く。F00 §20.4）。 */
    private final TeamContentCapGuard teamContentCapGuard;

    /**
     * チームに紐づく会計年度一覧を取得する。
     *
     * @param teamId チームID
     * @return 会計年度一覧
     */
    @GetMapping
    public ApiResponse<List<FiscalYearResponse>> list(@PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        teamContentCapGuard.requireWithinCap(userId, teamId);
        return ApiResponse.of(budgetFiscalYearService.listByScope("TEAM", teamId));
    }

    /**
     * チームに紐づく会計年度を作成する。
     *
     * @param teamId チームID
     * @param request 作成リクエスト
     * @return 作成された会計年度
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<FiscalYearResponse> create(
            @PathVariable Long teamId,
            @Valid @RequestBody ScopedCreateFiscalYearRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        CreateFiscalYearRequest scopedRequest = new CreateFiscalYearRequest(
                request.name(), request.startDate(), request.endDate(), teamId, "TEAM");
        return ApiResponse.of(budgetFiscalYearService.create("TEAM", teamId, scopedRequest));
    }
}
