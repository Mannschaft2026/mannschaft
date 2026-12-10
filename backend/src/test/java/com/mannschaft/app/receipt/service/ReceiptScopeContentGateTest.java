package com.mannschaft.app.receipt.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.ReceiptMapper;
import com.mannschaft.app.receipt.repository.ReceiptPresetRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W4（AC-0159-25）: 領収書管理の読み取り 2 入口（プリセット一覧・管理用の詳細／PDF）の門の結線テスト。
 *
 * <p>TEAM スコープだけが門（親チーム上限）を通る。ORGANIZATION スコープは従来どおり ADMIN 以上（挙動不変）。
 * 実 DB での 8 区分は {@code BudgetScopeContentAccessMatrixIT} 内の領収書の追加検証。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W4 receipt の読み取り入口の門の結線（AC-0159-25）")
class ReceiptScopeContentGateTest {

    private static final Long USER_ID = 7L;
    private static final Long TEAM_ID = 11L;
    private static final Long ORG_ID = 12L;
    private static final Long RECEIPT_ID = 41L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private ReceiptPresetRepository presetRepository;
    @Mock private ReceiptMapper receiptMapper;
    @Mock private ReceiptService receiptService;

    @InjectMocks private ReceiptPresetService presetService;
    @InjectMocks private ReceiptManagementReadFacade readFacade;

    @Test
    @DisplayName("プリセット一覧（TEAM）: 門が拒否したらプリセットを引かない")
    void listPresetsTeamDenied() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        assertThatThrownBy(() -> presetService.listPresets(ReceiptScopeType.TEAM, TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(presetRepository);
        verify(accessControlService, never()).checkMembership(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("プリセット一覧（ORGANIZATION）: 従来どおり ADMIN 以上で、門は通さない（挙動不変）")
    void listPresetsOrganizationUnchanged() {
        presetService.listPresets(ReceiptScopeType.ORGANIZATION, ORG_ID, USER_ID);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        verify(scopeContentAccessGate, never()).checkScopeContentAccess(USER_ID, ORG_ID, "ORGANIZATION");
    }

    @Test
    @DisplayName("管理用の領収書詳細（TEAM）: 門が拒否したら本文を返さない")
    void getReceiptTeamDenied() {
        given(receiptService.resolveManagementReadScope(ReceiptScopeType.TEAM, TEAM_ID, RECEIPT_ID))
                .willReturn(new ReceiptService.ReceiptReadScope(ReceiptScopeType.TEAM, TEAM_ID));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        assertThatThrownBy(() -> readFacade.getReceipt(ReceiptScopeType.TEAM, TEAM_ID, RECEIPT_ID, USER_ID))
                .isInstanceOf(BusinessException.class);
        verify(receiptService, never()).getReceipt(ReceiptScopeType.TEAM, TEAM_ID, RECEIPT_ID);
        verify(accessControlService, never()).checkMembership(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("管理用の領収書 PDF（TEAM）: 門が拒否したら PDF を返さない")
    void getReceiptPdfTeamDenied() {
        given(receiptService.resolveManagementReadScope(ReceiptScopeType.TEAM, TEAM_ID, RECEIPT_ID))
                .willReturn(new ReceiptService.ReceiptReadScope(ReceiptScopeType.TEAM, TEAM_ID));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        assertThatThrownBy(() -> readFacade.getReceiptPdf(ReceiptScopeType.TEAM, TEAM_ID, RECEIPT_ID, USER_ID, null))
                .isInstanceOf(BusinessException.class);
        verify(receiptService, never()).getReceiptPdf(ReceiptScopeType.TEAM, TEAM_ID, RECEIPT_ID, null);
    }

    @Test
    @DisplayName("管理用の領収書詳細（ORGANIZATION）: 従来どおり ADMIN 以上（挙動不変）")
    void getReceiptOrganizationUnchanged() {
        given(receiptService.resolveManagementReadScope(ReceiptScopeType.ORGANIZATION, ORG_ID, RECEIPT_ID))
                .willReturn(new ReceiptService.ReceiptReadScope(ReceiptScopeType.ORGANIZATION, ORG_ID));
        readFacade.getReceipt(ReceiptScopeType.ORGANIZATION, ORG_ID, RECEIPT_ID, USER_ID);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        verify(scopeContentAccessGate, never()).checkScopeContentAccess(USER_ID, ORG_ID, "ORGANIZATION");
    }
}
