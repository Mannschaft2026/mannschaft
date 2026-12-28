package com.mannschaft.app.resident;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.resident.repository.DwellingUnitRepository;
import com.mannschaft.app.resident.repository.PropertyListingRepository;
import com.mannschaft.app.resident.repository.ResidentRegistryRepository;
import com.mannschaft.app.resident.service.DwellingUnitService;
import com.mannschaft.app.resident.service.PropertyListingService;
import com.mannschaft.app.resident.service.ResidentDocumentService;
import com.mannschaft.app.resident.service.ResidentRegistryService;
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
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W1: 居住者・居室・物件掲示板（resident）の読み取りは共通の門を通る（AC-0159-25）。
 *
 * <p>居室・物件掲示の一覧／詳細が従来の在籍確認（checkMembership / isMember）を直接呼ばず、門の
 * checkScopeContentAccess に委ねることを固定する。居住者・書類・問い合わせも、対象を引く前に門を通る。
 * HTTP の 8 区分は ResidentScopeContentAccessMatrixIT、開示範囲は ResidentDisclosureContractTest。</p>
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
    @Mock private DwellingUnitRepository dwellingUnitRepository;
    @Mock private ResidentRegistryRepository residentRepository;
    @Mock private PropertyListingRepository listingRepository;
    @InjectMocks private ResidentRegistryService residentRegistryService;
    @InjectMocks private ResidentDocumentService residentDocumentService;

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
    @DisplayName("居住者・書類・問い合わせの一覧は、対象を引く前に門が拒否したら COMMON_002（対象の有無を見せない）")
    void 対象を引く前に門を通る() {
        denyRead();
        assertForbidden(() -> residentRegistryService.listByTeamUnit(USER, TEAM, 1L));
        assertForbidden(() -> residentDocumentService.listByTeamResident(USER, TEAM, 1L));
        assertForbidden(() -> propertyListingService.listInquiriesByTeam(USER, TEAM, 1L));
        verifyNoInteractions(dwellingUnitRepository, residentRepository, listingRepository);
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
