package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.ShiftBudgetJournalSources;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mapping.PropertyPath;
import org.springframework.data.mapping.PropertyReferenceException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CMP-261224-1312: シフト予算の締め後訂正の差額仕訳（{@link ShiftBudgetJournalSources#CORRECTION}）の金額の公開範囲。
 * 取引の一覧・詳細・CSV は本クラスを通して金額を返す。
 *
 * <p>金額は、会計年度の組織の BUDGET_ADMIN（組織への在籍と権限の両方。訂正履歴と同じ条件）にだけ返す。
 * チーム割当の差額仕訳はチームスコープだが、組織の会計年度にあればその組織で判定する。組織の会計年度でない
 * （組織の権限で判定できない）差額仕訳は返さない。ほかの取引の金額は対象外。
 * 金額を返さない閲覧者には、差額仕訳のある年度の一覧で金額順の指定も適用しない。</p>
 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetCorrectionAmountPolicy {

    private static final String ORGANIZATION = "ORGANIZATION";

    private final BudgetFiscalYearRepository fiscalYearRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final BudgetTransactionRepository transactionRepository;

    /**
     * 閲覧者に金額を返さない取引の ID。権限の判定は呼び出し1回につき高々1回で、差額仕訳が無ければ判定しない。
     *
     * @param userId       閲覧者
     * @param fiscalYearId {@code rows} が属する会計年度
     * @param rows         返そうとしている取引（同じ会計年度のもの）
     */
    Set<Long> hiddenAmountIds(Long userId, Long fiscalYearId, Collection<BudgetTransactionEntity> rows) {
        return viewerOf(userId, fiscalYearId).hiddenAmountIds(rows);
    }

    /** 1リクエストの閲覧者。並び指定と金額の両方を扱う一覧では、これを1つ作って権限の判定を共有する。 */
    Viewer viewerOf(Long userId, Long fiscalYearId) {
        return new Viewer(userId, fiscalYearId);
    }

    final class Viewer {

        private final Long userId;
        private final Long fiscalYearId;
        /** 未判定は null。 */
        private Boolean budgetAdmin;

        private Viewer(Long userId, Long fiscalYearId) {
            this.userId = userId;
            this.fiscalYearId = fiscalYearId;
        }

        /**
         * 一覧に適用するページ指定。金額を返さない閲覧者で、年度に差額仕訳があるときは、金額の並び指定を外す。
         * 残りの並びは保ち、同じ順位の順序がページをまたいで揺れないよう id を末尾に足す。
         */
        Pageable sortable(Pageable pageable) {
            if (pageable.getSort().stream().noneMatch(order -> isAmount(order.getProperty()))
                    || !transactionRepository.existsByFiscalYearIdAndSourceType(
                            fiscalYearId, ShiftBudgetJournalSources.CORRECTION)
                    || isBudgetAdmin()) {
                return pageable;
            }
            List<Sort.Order> orders = new ArrayList<>(pageable.getSort().stream()
                    .filter(order -> !isAmount(order.getProperty()))
                    .toList());
            orders.add(Sort.Order.asc("id"));
            // 受け取るページ指定は HTTP の解決時点で max-page-size（= PageRequests の上限）に収まるため、件数は変わらない
            return PageRequests.of(pageable.getPageNumber(), pageable.getPageSize(), Sort.by(orders));
        }

        Set<Long> hiddenAmountIds(Collection<BudgetTransactionEntity> rows) {
            Set<Long> corrections = rows.stream()
                    .filter(row -> ShiftBudgetJournalSources.CORRECTION.equals(row.getSourceType()))
                    .map(BudgetTransactionEntity::getId)
                    .collect(Collectors.toSet());
            if (corrections.isEmpty() || isBudgetAdmin()) {
                return Collections.emptySet();
            }
            return corrections;
        }

        private boolean isBudgetAdmin() {
            if (budgetAdmin == null) {
                budgetAdmin = isBudgetAdminOfFiscalYear(userId, fiscalYearId);
            }
            return budgetAdmin;
        }
    }

    /** 並び指定の属性名を Spring Data と同じ解決（大文字始まりなどの指定ゆれを含む）で判定する。 */
    private static boolean isAmount(String property) {
        try {
            return "amount".equals(PropertyPath.from(property, BudgetTransactionEntity.class).toDotPath());
        } catch (PropertyReferenceException e) {
            // 解決できない指定は外さずに渡し、問い合わせ側の従来どおりのエラーにする
            return false;
        }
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
