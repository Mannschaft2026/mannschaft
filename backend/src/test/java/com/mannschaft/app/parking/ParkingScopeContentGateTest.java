package com.mannschaft.app.parking;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.parking.service.ParkingAccessGuard;
import com.mannschaft.app.parking.service.ParkingSettingsService;
import com.mannschaft.app.parking.service.ParkingSpaceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-W1: 駐車場（F09.3）の読み取りは共通の門（{@link ScopeContentAccessGate}）を通る（AC-0159-25）。
 *
 * <p>非公開チーム（MEMBERS_AND_ABOVE）の上限は門が持つ。ここでは「読み取り入口が従来の在籍確認
 * （checkMembership / isMember）を直接呼ばず、門の checkScopeContentAccess に委ねること」「中身を返さない書き込みは
 * checkMembershipForWrite に分かれていること」を固定する。上限そのものの真理値表は
 * ScopeContentAccessGateTruthTableTest、HTTP の 8 区分は ParkingScopeContentAccessMatrixIT。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W1 parking の読み取りは共通の門を通る（AC-0159-25）")
class ParkingScopeContentGateTest {

    private static final Long USER = 11L;
    private static final Long TEAM = 22L;
    private static final String TEAM_TYPE = "TEAM";
    private static final Pageable PAGE = PageRequest.of(0, 20);

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @InjectMocks private ParkingSpaceService spaceService;
    @InjectMocks private ParkingSettingsService settingsService;
    @InjectMocks private ParkingAccessGuard guard;

    private void denyRead() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER, TEAM, TEAM_TYPE);
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    private void verifyLegacyMembershipNotUsed() {
        verify(accessControlService, never()).checkMembership(any(), any(), any());
        verify(accessControlService, never()).isMember(any(), any(), any());
    }

    @Test
    @DisplayName("区画一覧は門が拒否したら COMMON_002（従来の在籍確認を呼ばない）")
    void 区画一覧は門を通る() {
        denyRead();
        assertForbidden(() -> spaceService.list(TEAM_TYPE, TEAM, null, null, null, PAGE, USER));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("空き区画一覧は門が拒否したら COMMON_002")
    void 空き区画一覧は門を通る() {
        denyRead();
        assertForbidden(() -> spaceService.listVacant(TEAM_TYPE, TEAM, USER));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("統計は門が拒否したら COMMON_002")
    void 統計は門を通る() {
        denyRead();
        assertForbidden(() -> spaceService.getStats(TEAM_TYPE, TEAM, USER));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("設定の取得は門が拒否したら COMMON_002")
    void 設定取得は門を通る() {
        denyRead();
        assertForbidden(() -> settingsService.getSettings(TEAM_TYPE, TEAM, USER));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("読み取りの入口ガードは門の checkScopeContentAccess へ委ねる")
    void 入口ガードの読み取りは門を通る() {
        denyRead();
        assertForbidden(() -> guard.requireScopeMember(TEAM_TYPE, TEAM, USER));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("中身を返さない書き込みの入口ガードは checkMembershipForWrite に分かれ、読み取りの上限を課さない")
    void 書き込みの入口ガードは書き込み用の門を通る() {
        assertThatCode(() -> guard.requireScopeMemberForWrite(TEAM_TYPE, TEAM, USER)).doesNotThrowAnyException();
        verify(scopeContentAccessGate).checkMembershipForWrite(USER, TEAM, TEAM_TYPE);
        verify(scopeContentAccessGate, never()).checkScopeContentAccess(any(), any(), any());
        verifyLegacyMembershipNotUsed();
    }
}
