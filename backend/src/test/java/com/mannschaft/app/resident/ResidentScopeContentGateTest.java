package com.mannschaft.app.resident;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.resident.service.DwellingUnitService;
import com.mannschaft.app.resident.service.PropertyListingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-W1: 居住者・居室・物件掲示板（resident）の読み取りは共通の門を通る（AC-0159-25）。
 *
 * <p>居室・物件掲示の一覧／詳細が従来の在籍確認（checkMembership / isMember）を直接呼ばず、門の
 * checkScopeContentAccess に委ねることを固定する。居室由来のスコープで解決する居住者・書類・問い合わせの
 * 読み取りと HTTP の 8 区分は ResidentScopeContentAccessMatrixIT。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W1 resident の読み取りは共通の門を通る（AC-0159-25）")
class ResidentScopeContentGateTest {

    private static final Long USER = 11L;
    private static final Long TEAM = 22L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @InjectMocks private DwellingUnitService dwellingUnitService;
    @InjectMocks private PropertyListingService propertyListingService;

    private void denyRead() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER, TEAM, "TEAM");
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("居室の一覧・詳細は門が拒否したら COMMON_002（従来の在籍確認を呼ばない）")
    void 居室は門を通る() {
        denyRead();
        assertForbidden(() -> dwellingUnitService.listByTeam(USER, TEAM, PageRequest.of(0, 20)));
        assertForbidden(() -> dwellingUnitService.getByTeam(USER, TEAM, 1L));
        verify(accessControlService, never()).checkMembership(any(), any(), any());
        verify(accessControlService, never()).isMember(any(), any(), any());
    }

    @Test
    @DisplayName("物件掲示の一覧・詳細は門が拒否したら COMMON_002（従来の在籍確認を呼ばない）")
    void 物件掲示は門を通る() {
        denyRead();
        assertForbidden(() -> propertyListingService.listByTeam(USER, TEAM, null, null, PageRequest.of(0, 20)));
        assertForbidden(() -> propertyListingService.getByTeam(USER, TEAM, 1L));
        verify(accessControlService, never()).checkMembership(any(), any(), any());
        verify(accessControlService, never()).isMember(any(), any(), any());
    }
}
