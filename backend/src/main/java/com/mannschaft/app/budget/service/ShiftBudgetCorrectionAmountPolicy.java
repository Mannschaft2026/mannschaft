package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.ShiftBudgetJournalSources;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CMP-261224-1312: シフト予算の締め後訂正の差額仕訳（{@link ShiftBudgetJournalSources#CORRECTION}）の金額の公開範囲。
 * 取引の一覧・詳細・CSV は本クラスを通して金額を返す。
 *
 * <p>金額は、会計年度の組織の BUDGET_ADMIN（組織への在籍と権限の両方。訂正履歴と同じ条件）にだけ返す。
 * チーム割当の差額仕訳はチームスコープだが、組織の会計年度にあればその組織で判定する。組織の会計年度でない
 * （組織の権限で判定できない）差額仕訳は返さない。ほかの取引の金額は対象外。</p>
 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetCorrectionAmountPolicy {

    private static final String ORGANIZATION = "ORGANIZATION";

    private final BudgetFiscalYearRepository fiscalYearRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 閲覧者に金額を返さない取引の ID。権限の判定は呼び出し1回につき高々1回で、差額仕訳が無ければ判定しない。
     *
     * @param userId       閲覧者
     * @param fiscalYearId {@code rows} が属する会計年度
     * @param rows         返そうとしている取引（同じ会計年度のもの）
     */
    Set<Long> hiddenAmountIds(Long userId, Long fiscalYearId, Collection<BudgetTransactionEntity> rows) {
        Set<Long> corrections = rows.stream()
                .filter(row -> ShiftBudgetJournalSources.CORRECTION.equals(row.getSourceType()))
                .map(BudgetTransactionEntity::getId)
                .collect(Collectors.toSet());
        if (corrections.isEmpty() || isBudgetAdminOfFiscalYear(userId, fiscalYearId)) {
            return Collections.emptySet();
        }
        return corrections;
    }

    /** {@code hiddenIds} に含まれる取引は null、ほかは取引の金額。 */
    static BigDecimal visibleAmount(BudgetTransactionEntity entity, Set<Long> hiddenIds) {
        return hiddenIds.contains(entity.getId()) ? null : entity.getAmount();
    }

    private boolean isBudgetAdminOfFiscalYear(Long userId, Long fiscalYearId) {
        return fiscalYearRepository.findById(fiscalYearId)
                .filter(fy -> ORGANIZATION.equals(fy.getScopeType()))
                .map(fy -> scopeContentAccessGate.hasScopeEffectivePermission(
                        userId, fy.getScopeId(), ORGANIZATION, "BUDGET_ADMIN"))
                .orElse(false);
    }
}
