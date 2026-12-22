package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.repository.BudgetCategoryRepository;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetReportRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetReportEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W4（AC-0159-25）: 予算（budget）の読み取り 7 経路が、親チーム上限の門を通ることの結線テスト。
 *
 * <p>取引の一覧・詳細・作成（応答に取引内容を含む書き込み）・取消系の存在秘匿（{@code requireMemberOrConceal}）、
 * 報告書の一覧・ダウンロード URL、前年度カテゴリのコピーの入口を、会計年度・取引・報告書が属する<b>実スコープ</b>で判定する。
 * 実 DB での 8 区分は {@code BudgetScopeContentAccessMatrixIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W4 budget の読み取り経路の門の結線（AC-0159-25）")
class BudgetScopeContentGateTest {

    private static final Long USER_ID = 7L;
    private static final Long TEAM_ID = 11L;
    private static final Long FY_ID = 31L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private BudgetFiscalYearService fiscalYearService;
    @Mock private BudgetTransactionRepository transactionRepository;
    @Mock private BudgetReportRepository reportRepository;
    @Mock private BudgetCategoryRepository categoryRepository;
    @Mock private BudgetFiscalYearRepository fiscalYearRepository;

    @InjectMocks private BudgetTransactionService transactionService;
    @InjectMocks private BudgetReportService reportService;
    @InjectMocks private BudgetCategoryService categoryService;

    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeEach
    void setUp() {
        securityUtils = Mockito.mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    private BudgetFiscalYearEntity fiscalYear() {
        BudgetFiscalYearEntity fy = mock(BudgetFiscalYearEntity.class);
        given(fy.getScopeId()).willReturn(TEAM_ID);
        given(fy.getScopeType()).willReturn("TEAM");
        return fy;
    }

    private void gateDeniesRead() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("R-budget-3 取引一覧（BudgetTransactionService#listByScope）: 門が拒否したら取引を引かない")
    void listByScope() {
        BudgetFiscalYearEntity fy = fiscalYear();
        given(fiscalYearService.findById(FY_ID)).willReturn(fy);
        gateDeniesRead();
        assertThatThrownBy(() -> transactionService.listByScope(FY_ID, PageRequest.of(0, 20)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(transactionRepository);
        verify(accessControlService, never()).checkMembership(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("取引の作成（BudgetTransactionService#create。応答に取引内容を含む書き込み）: 門が拒否したら保存しない")
    void create() {
        BudgetFiscalYearEntity fy = fiscalYear();
        given(fiscalYearService.findById(FY_ID)).willReturn(fy);
        gateDeniesRead();
        var request = new com.mannschaft.app.budget.dto.CreateTransactionRequest(
                FY_ID, 1L, "EXPENSE", java.math.BigDecimal.TEN, java.time.LocalDate.now(), "t", null, null, null);
        assertThatThrownBy(() -> transactionService.create(request)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(transactionRepository);
    }

    @Test
    @DisplayName("取引の詳細（BudgetTransactionService#getById）: 取引の実スコープで門が拒否したら本文を返さない")
    void getById() {
        BudgetTransactionEntity tx = mock(BudgetTransactionEntity.class);
        given(tx.getScopeId()).willReturn(TEAM_ID);
        given(tx.getScopeType()).willReturn("TEAM");
        given(transactionRepository.findById(5L)).willReturn(Optional.of(tx));
        gateDeniesRead();
        assertThatThrownBy(() -> transactionService.getById(5L, TEAM_ID, "TEAM"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("添付系の存在秘匿（requireMemberOrConceal。generateUploadUrl 経由）: 上限を越える在籍者も、非所属と同じ取引 404（BUDGET_009）に畳む")
    void requireMemberOrConceal() {
        BudgetTransactionEntity tx = mock(BudgetTransactionEntity.class);
        given(tx.getScopeId()).willReturn(TEAM_ID);
        given(tx.getScopeType()).willReturn("TEAM");
        given(transactionRepository.findById(5L)).willReturn(Optional.of(tx));
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> transactionService.generateUploadUrl(5L, "a.png", "image/png"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(BudgetErrorCode.BUDGET_009));
        verify(accessControlService, never()).isMember(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("報告書一覧（BudgetReportService#listByFiscalYear）: 門が拒否したら報告書を引かない")
    void listReports() {
        BudgetFiscalYearEntity fy = fiscalYear();
        given(fiscalYearService.findById(FY_ID)).willReturn(fy);
        gateDeniesRead();
        assertThatThrownBy(() -> reportService.listByFiscalYear(FY_ID)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(reportRepository);
    }

    @Test
    @DisplayName("報告書のダウンロード URL（BudgetReportService#getDownloadUrl）: 上限を越えるなら不在と同じ 404（BUDGET_010）")
    void downloadUrl() {
        BudgetReportEntity report = mock(BudgetReportEntity.class);
        given(report.getScopeId()).willReturn(TEAM_ID);
        given(report.getScopeType()).willReturn("TEAM");
        given(reportRepository.findById(9L)).willReturn(Optional.of(report));
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> reportService.getDownloadUrl(9L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(BudgetErrorCode.BUDGET_010));
        verify(accessControlService, never()).isMember(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("前年度カテゴリのコピー（BudgetCategoryService#copyFromPreviousYear）: 上限を越えるなら年度不在と同じ 404（BUDGET_003）")
    void copyFromPreviousYear() {
        BudgetFiscalYearEntity target = fiscalYear();
        BudgetFiscalYearEntity source = mock(BudgetFiscalYearEntity.class);
        given(fiscalYearRepository.findById(1L)).willReturn(Optional.of(source));
        given(fiscalYearRepository.findById(2L)).willReturn(Optional.of(target));
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> categoryService.copyFromPreviousYear(1L, 2L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(BudgetErrorCode.BUDGET_003));
        verify(accessControlService, never()).isMember(USER_ID, TEAM_ID, "TEAM");
        verify(accessControlService, never()).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
    }
}
