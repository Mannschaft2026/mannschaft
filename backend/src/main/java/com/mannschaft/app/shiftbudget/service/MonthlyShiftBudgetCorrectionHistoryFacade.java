package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionHistoryView;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.time.format.DateTimeParseException;

/**
 * CMP-260909-2152 締め後訂正の読取段取り役（{@code @Transactional} を付けない）。
 *
 * <p>履歴（締め事実・訂正行）と「締め後に未計上の勤務」候補を、shiftbudget の値と budget の訂正値を
 * 合成して返す。新しい表は作らない。履歴は組織 BUDGET_VIEW（明細ごとの勤務時間・時給・金額・行ごとの増減額は組織 BUDGET_ADMIN だけ）。
 * SYSTEM_ADMIN 単独は拒否する。</p>
 */
@Component
@RequiredArgsConstructor
public class MonthlyShiftBudgetCorrectionHistoryFacade {

    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetScopeAccessPolicy scopePolicy;
    private final ShiftBudgetCorrectionSnapshotService snapshotService;
    private final ShiftBudgetCorrectionQueryService queryService;

    /** 締め事実と訂正履歴（revision 昇順、1ページ最大100件）。 */
    public ShiftBudgetCorrectionHistoryView history(Long organizationId, Long allocationId, String yearMonth,
                                                    int page, int size) {
        featureService.requireEnabled(organizationId);
        Long userId = SecurityUtils.getCurrentUserId();
        scopePolicy.requireBudgetView(userId, organizationId);
        YearMonth month = parseMonth(yearMonth);
        ShiftBudgetCorrectionSnapshotService.Facts facts = snapshotService.snapshot(organizationId, allocationId, month);
        if (!facts.closeEventPresent()) {
            // α の締めイベント（CLOSED）が無ければ未締め（α の BUDGET_024）
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        // 原月次仕訳の日付は締めイベントが持つ（α: min(締め期間の終了日, 割当の終了日)。暦月末とは限らない）
        // 明細ごとの勤務時間・時給・金額（2026-12-16 マスター裁可）と行ごとの増減額（2026-12-24 同）は組織 BUDGET_ADMIN の
        // 閲覧者だけ。BUDGET_VIEW のみには種別・日時・理由・操作者と月全体の増減の合計を返す
        return queryService.history(allocationId, month.toString(), facts.journalDate(), page, size, facts.snapshot(),
                scopePolicy.isBudgetAdmin(userId, organizationId));
    }

    private static YearMonth parseMonth(String yearMonth) {
        try {
            return YearMonth.parse(yearMonth);
        } catch (DateTimeParseException e) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
    }
}
