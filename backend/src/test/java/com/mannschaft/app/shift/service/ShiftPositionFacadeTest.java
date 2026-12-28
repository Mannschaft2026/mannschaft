package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.CreatePositionRequest;
import com.mannschaft.app.shift.dto.UpdatePositionRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ShiftPositionFacade} の単体テスト（CMP-260923-0954 W1 の作り替え）。
 * 順序（scope 解決 → 認可 → tx 本体）と、認可で拒否したら tx 本体を呼ばないことを固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftPositionFacade 単体テスト")
class ShiftPositionFacadeTest {

    private static final Long TEAM_ID = 1L;
    private static final Long POSITION_ID = 50L;
    private static final Long USER_ID = 900L;

    @Mock private com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService scopeLifecycleLockService;
    @Mock private com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery teamLifecycleQuery;

    @org.junit.jupiter.api.BeforeEach
    void lifecycleParent() {
        org.mockito.Mockito.lenient().when(teamLifecycleQuery.readCommittedState(TEAM_ID))
                .thenReturn(java.util.Optional.of(new com.mannschaft.app.common.ScopeClosureState(false, 0L)));
    }

    @Mock
    private ShiftPositionService positionService;

    /** CMP-261125-2114: 管理操作の判定（ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ）。 */
    @Mock
    private ShiftManageAccessGate manageGate;

    @Mock
    private AccessControlService accessControlService;

    @InjectMocks
    private ShiftPositionFacade facade;

    @Test
    @DisplayName("更新_scope解決→管理者認可→tx本体の順")
    void 更新_順序() {
        UpdatePositionRequest req = new UpdatePositionRequest("ホール", null, null);
        given(positionService.resolvePositionScope(POSITION_ID))
                .willReturn(new ShiftPositionService.PositionScope(TEAM_ID));

        facade.updatePosition(POSITION_ID, req, USER_ID);

        InOrder order = inOrder(positionService, manageGate);
        order.verify(positionService).resolvePositionScope(POSITION_ID);
        order.verify(manageGate).requireManageOrConceal(USER_ID, TEAM_ID, ShiftErrorCode.SHIFT_POSITION_NOT_FOUND);
        order.verify(positionService).updatePosition(POSITION_ID, req, TEAM_ID, 0L);
    }

    @Test
    @DisplayName("削除_scope解決→管理者認可→tx本体の順、認可拒否ならtx本体を呼ばない")
    void 削除_順序と拒否() {
        given(positionService.resolvePositionScope(POSITION_ID))
                .willReturn(new ShiftPositionService.PositionScope(TEAM_ID));

        facade.deletePosition(POSITION_ID, USER_ID);

        InOrder order = inOrder(positionService, manageGate);
        order.verify(positionService).resolvePositionScope(POSITION_ID);
        order.verify(manageGate).requireManageOrConceal(USER_ID, TEAM_ID, ShiftErrorCode.SHIFT_POSITION_NOT_FOUND);
        order.verify(positionService).deletePosition(POSITION_ID, TEAM_ID, 0L);

        org.mockito.Mockito.clearInvocations(positionService);
        doThrow(new BusinessException(ShiftErrorCode.SHIFT_POSITION_NOT_FOUND)).when(manageGate)
                .requireManageOrConceal(any(), any(), any());
        assertThatThrownBy(() -> facade.deletePosition(POSITION_ID, USER_ID)).isInstanceOf(BusinessException.class);
        verify(positionService, never()).deletePosition(any(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("作成_管理操作の判定（requireManage）の後にtx本体／拒否ならtx本体を呼ばない（SYSTEM_ADMIN の短絡は無い。CMP-261125-2114）")
    void 作成_認可() {
        CreatePositionRequest req = new CreatePositionRequest("ホール", 2);
        facade.createPosition(TEAM_ID, req, USER_ID);
        InOrder order = inOrder(manageGate, positionService);
        order.verify(manageGate).requireManage(USER_ID, TEAM_ID);
        order.verify(positionService).createPosition(TEAM_ID, req, 0L);
        verify(accessControlService, never()).isSystemAdmin(any());

        org.mockito.Mockito.clearInvocations(positionService);
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(manageGate)
                .requireManage(USER_ID, TEAM_ID);
        assertThatThrownBy(() -> facade.createPosition(TEAM_ID, req, USER_ID)).isInstanceOf(BusinessException.class);
        verify(positionService, never()).createPosition(any(), any(), anyLong());
    }

    @Test
    @DisplayName("一覧_非メンバー・SUPPORTERは403 COMMON_002でtx本体を呼ばない／メンバーは通る")
    void 一覧_認可() {
        // 在籍の判定は共通の門（ShiftManageAccessGate#canAccessContent。親チーム上限込み。CMP-261124-0159 PR-W5）
        given(manageGate.canAccessContent(USER_ID, TEAM_ID)).willReturn(false, true, true);
        given(accessControlService.isSupporter(USER_ID, TEAM_ID, "TEAM")).willReturn(true, false);

        // 非メンバー
        assertThatThrownBy(() -> facade.listPositions(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(t -> assertThat(((BusinessException) t).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
        // メンバーだが SUPPORTER
        assertThatThrownBy(() -> facade.listPositions(TEAM_ID, USER_ID)).isInstanceOf(BusinessException.class);
        verify(positionService, never()).listPositions(any());
        // 一般メンバー
        facade.listPositions(TEAM_ID, USER_ID);
        verify(positionService).listPositions(TEAM_ID);
    }
}
