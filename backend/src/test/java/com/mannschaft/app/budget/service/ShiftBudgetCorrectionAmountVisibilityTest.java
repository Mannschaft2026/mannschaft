package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetApprovalStatus;
import com.mannschaft.app.budget.BudgetTransactionType;
import com.mannschaft.app.budget.ShiftBudgetJournalSources;
import com.mannschaft.app.budget.dto.TransactionResponse;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261224-1312: 差額仕訳の金額を伏せるための権限判定は1リクエストにつき1回（行ごとに問い合わせない）。
 * 差額仕訳が無ければ判定しない。
 */
@DisplayName("CMP-261224-1312 差額仕訳の金額の権限判定は1リクエスト1回")
class ShiftBudgetCorrectionAmountVisibilityTest {

    private static final Long USER_ID = 100L;
    private static final Long ORG_ID = 9L;
    private static final Long FY_ID = 1L;

    /** 依存の型ごとに1つのモック。サービスの依存の増減に追従するため、コンストラクタ引数の型から組み立てる。 */
    private final Map<Class<?>, Object> mocks = new HashMap<>();
    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeEach
    void setUp() {
        securityUtils = Mockito.mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
        BudgetFiscalYearEntity fy = BudgetFiscalYearEntity.builder()
                .scopeType("ORGANIZATION").scopeId(ORG_ID).name("2026年度")
                .startDate(LocalDate.of(2026, 4, 1)).endDate(LocalDate.of(2027, 3, 31)).createdBy(1L).build();
        when(dependency(BudgetFiscalYearService.class).findById(FY_ID)).thenReturn(fy);
        when(dependency(BudgetFiscalYearRepository.class).findById(FY_ID)).thenReturn(Optional.of(fy));
        when(dependency(ScopeContentAccessGate.class).canAccessScopeContent(anyLong(), anyLong(), anyString()))
                .thenReturn(true);
        when(dependency(BudgetCategoryService.class).requireHistoricalById(any(), any()))
                .thenReturn(mock(HistoricalBudgetCategory.class));
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    @SuppressWarnings("unchecked")
    private <T> T dependency(Class<T> type) {
        return (T) mocks.computeIfAbsent(type, Mockito::mock);
    }

    private <T> T construct(Class<T> type) throws Exception {
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Class<?>[] parameterTypes = constructor.getParameterTypes();
        Object[] args = new Object[parameterTypes.length];
        for (int i = 0; i < args.length; i++) {
            // 同じパッケージの金額の公開範囲の部品は実物を使う
            args[i] = parameterTypes[i].getSimpleName().endsWith("AmountPolicy")
                    ? construct(parameterTypes[i])
                    : dependency(parameterTypes[i]);
        }
        return type.cast(constructor.newInstance(args));
    }

    private static BudgetTransactionEntity transaction(Long id, String sourceType) {
        BudgetTransactionEntity entity = BudgetTransactionEntity.builder()
                .fiscalYearId(FY_ID).categoryId(2L).scopeType("ORGANIZATION").scopeId(ORG_ID)
                .transactionType(BudgetTransactionType.EXPENSE).amount(new BigDecimal("1200"))
                .transactionDate(LocalDate.of(2026, 6, 30)).title("取引").approvalStatus(BudgetApprovalStatus.APPROVED)
                .sourceType(sourceType).recordedBy(1L).build();
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private void rows(BudgetTransactionEntity... entities) {
        BudgetTransactionRepository repository = dependency(BudgetTransactionRepository.class);
        when(repository.findByFiscalYearId(FY_ID)).thenReturn(List.of(entities));
        when(repository.findByFiscalYearId(org.mockito.ArgumentMatchers.eq(FY_ID), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(entities)));
    }

    @Test
    @DisplayName("一覧: 差額仕訳が複数でも権限の問い合わせは1回")
    void list_judgesOnce() throws Exception {
        rows(transaction(1L, ShiftBudgetJournalSources.CORRECTION),
                transaction(2L, ShiftBudgetJournalSources.CORRECTION), transaction(3L, null));

        List<TransactionResponse> data = construct(BudgetTransactionService.class)
                .listByScope(FY_ID, PageRequest.of(0, 20)).getData();

        verify(dependency(ScopeContentAccessGate.class), times(1))
                .hasScopeEffectivePermission(USER_ID, ORG_ID, "ORGANIZATION", "BUDGET_ADMIN");
        org.assertj.core.api.Assertions.assertThat(data).extracting(TransactionResponse::amount)
                .containsExactly(null, null, new BigDecimal("1200"));
    }

    @Test
    @DisplayName("CSV: 差額仕訳が複数でも権限の問い合わせは1回")
    void export_judgesOnce() throws Exception {
        rows(transaction(1L, ShiftBudgetJournalSources.CORRECTION),
                transaction(2L, ShiftBudgetJournalSources.CORRECTION));

        construct(BudgetCsvService.class).export(FY_ID);

        verify(dependency(ScopeContentAccessGate.class), times(1))
                .hasScopeEffectivePermission(USER_ID, ORG_ID, "ORGANIZATION", "BUDGET_ADMIN");
    }

    @Test
    @DisplayName("一覧の金額順: 金額の指定を外して id を末尾に足し、権限の問い合わせは伏せ判定と合わせて1回")
    void list_amountSort_judgesOnce() throws Exception {
        rows(transaction(1L, ShiftBudgetJournalSources.CORRECTION));
        BudgetTransactionRepository repository = dependency(BudgetTransactionRepository.class);
        when(repository.existsByFiscalYearIdAndSourceType(FY_ID, ShiftBudgetJournalSources.CORRECTION))
                .thenReturn(true);

        construct(BudgetTransactionService.class).listByScope(FY_ID, PageRequest.of(1, 5,
                Sort.by(Sort.Order.desc("transactionDate"), Sort.Order.asc("Amount"))));

        verify(repository).findByFiscalYearId(FY_ID, PageRequest.of(1, 5,
                Sort.by(Sort.Order.desc("transactionDate"), Sort.Order.asc("id"))));
        verify(dependency(ScopeContentAccessGate.class), times(1))
                .hasScopeEffectivePermission(USER_ID, ORG_ID, "ORGANIZATION", "BUDGET_ADMIN");
    }

    @Test
    @DisplayName("金額を含まない並びでは差額仕訳の有無を問い合わせない")
    void list_otherSort_noExistsQuery() throws Exception {
        rows(transaction(3L, null));

        construct(BudgetTransactionService.class)
                .listByScope(FY_ID, PageRequest.of(0, 20, Sort.by("transactionDate")));

        verify(dependency(BudgetTransactionRepository.class), never())
                .existsByFiscalYearIdAndSourceType(anyLong(), anyString());
    }

    @Test
    @DisplayName("差額仕訳が無ければ権限を問い合わせない")
    void noCorrection_noJudgement() throws Exception {
        rows(transaction(3L, null), transaction(4L, ShiftBudgetJournalSources.MONTHLY));

        construct(BudgetTransactionService.class).listByScope(FY_ID, PageRequest.of(0, 20));
        construct(BudgetCsvService.class).export(FY_ID);

        verify(dependency(ScopeContentAccessGate.class), never())
                .hasScopeEffectivePermission(anyLong(), anyLong(), anyString(), anyString());
    }
}
