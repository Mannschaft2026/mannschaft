package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.CreateShiftRequestRequest;
import com.mannschaft.app.shift.dto.UpdateShiftRequestRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ShiftRequestFacade} の単体テスト（CMP-260923-0954 W1 の作り替え）。
 * 「scope 解決 → 認可 → tx 本体」の順序と、認可で拒否したら tx 本体を呼ばないことを固定する。
 * CMP-261229-1304 AC-3: 他人の希望の更新・削除を拒否したら、本人用・管理者入力用の tx 本体と監査ログのどこにも入らず、
 * scope 解決は 1 回（拒否が状態・期限・preference の検証より前で終わる）。
 * 認可の成否そのもの（主体 × 結果）は {@code ShiftRequestPositionScopeContractIT} が応答で固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftRequestFacade 単体テスト")
class ShiftRequestFacadeTest {

    private static final Long SCHEDULE_ID = 100L;
    private static final Long REQUEST_ID = 300L;
    private static final Long TEAM_ID = 1L;
    private static final Long OWNER_ID = 10L;
    private static final Long USER_ID = 11L;

    @Mock
    private ShiftRequestService requestService;


    /** CMP-261125-2114: 管理操作・閲覧の判定（ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN、閲覧は切替 ON の DEPUTY_ADMIN も）。 */
    @Mock
    private ShiftManageAccessGate manageGate;

    @Mock
    private RoleService roleService;

    /** CMP-261204-2259: 管理者入力の tx 本体と監査ログ。 */
    @Mock
    private ShiftRequestAdminInputService adminInputService;

    @Mock
    private com.mannschaft.app.auth.service.AuditLogService auditLogService;

    @InjectMocks
    private ShiftRequestFacade facade;

    /** 解決済みの scope（公開状態の値は Gate がモックなので判定には使われない）。 */
    private static final ShiftScheduleScope SCOPE = new ShiftScheduleScope(
            SCHEDULE_ID, TEAM_ID, com.mannschaft.app.shift.ShiftScheduleStatus.DRAFT, false);

    @Test
    @DisplayName("CMP-260905-1630 一覧・サマリー_scope解決は1回で、未公開の秘匿→閲覧認可の順")
    void 一覧とサマリー_scope解決1回と秘匿の順序() {
        given(requestService.resolveScheduleScope(SCHEDULE_ID)).willReturn(SCOPE);
        given(roleService.getMemberCandidateUserIdsByTeamId(TEAM_ID)).willReturn(List.of());
        given(manageGate.concealHiddenFromNonViewer(USER_ID, SCOPE, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND))
                .willReturn(ShiftManageAccessGate.ViewAccess.VIEWER);

        facade.listRequests(SCHEDULE_ID, USER_ID);
        facade.getRequestSummary(SCHEDULE_ID, USER_ID);

        InOrder order = inOrder(requestService, manageGate);
        for (int i = 0; i < 2; i++) {
            order.verify(requestService).resolveScheduleScope(SCHEDULE_ID);
            order.verify(manageGate).concealHiddenFromNonViewer(USER_ID, SCOPE, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            // 秘匿ゲートが評価した結果をそのまま閲覧認可へ渡す（canView を 2 回評価しない）。
            order.verify(manageGate).requireViewOrConceal(USER_ID, TEAM_ID, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                    ShiftManageAccessGate.ViewAccess.VIEWER);
        }
        // scope の解決は各 EP で 1 回だけ（2 EP で計 2 回）。スケジュールを別経路で読み直さない。
        verify(requestService, org.mockito.Mockito.times(2)).resolveScheduleScope(SCHEDULE_ID);
    }

    @Test
    @DisplayName("CMP-260905-1630 一覧・サマリー_未公開の秘匿で拒否したら閲覧認可・tx本体・候補照会を呼ばない")
    void 一覧とサマリー_秘匿で拒否() {
        given(requestService.resolveScheduleScope(SCHEDULE_ID)).willReturn(SCOPE);
        doThrow(new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND)).when(manageGate)
                .concealHiddenFromNonViewer(any(), any(), any());

        assertThatThrownBy(() -> facade.listRequests(SCHEDULE_ID, USER_ID)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> facade.getRequestSummary(SCHEDULE_ID, USER_ID)).isInstanceOf(BusinessException.class);
        verify(manageGate, never()).requireViewOrConceal(any(), any(), any());
        verify(manageGate, never()).requireViewOrConceal(any(), any(), any(), any());
        verify(requestService, never()).listRequests(any());
        verify(requestService, never()).getRequestSummary(any(), any());
        verifyNoInteractions(roleService);
    }

    @Test
    @DisplayName("一覧_scope解決→閲覧認可→tx本体の順")
    void 一覧_順序() {
        given(requestService.resolveScheduleScope(SCHEDULE_ID))
                .willReturn(SCOPE);

        facade.listRequests(SCHEDULE_ID, USER_ID);

        InOrder order = inOrder(requestService, manageGate);
        order.verify(requestService).resolveScheduleScope(SCHEDULE_ID);
        order.verify(manageGate).requireViewOrConceal(eq(USER_ID), eq(TEAM_ID),
                eq(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND), any());
        order.verify(requestService).listRequests(SCHEDULE_ID);
    }

    @Test
    @DisplayName("一覧_認可拒否_tx本体を呼ばない")
    void 一覧_拒否() {
        given(requestService.resolveScheduleScope(SCHEDULE_ID))
                .willReturn(SCOPE);
        doThrow(new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND)).when(manageGate)
                .requireViewOrConceal(any(), any(), any(), any());

        assertThatThrownBy(() -> facade.listRequests(SCHEDULE_ID, USER_ID)).isInstanceOf(BusinessException.class);
        verify(requestService, never()).listRequests(any());
    }

    @Test
    @DisplayName("サマリー_scope解決→閲覧認可→tx本体の順")
    void サマリー_順序() {
        given(requestService.resolveScheduleScope(SCHEDULE_ID))
                .willReturn(SCOPE);

        List<Long> candidates = List.of(5L, 6L);
        given(roleService.getMemberCandidateUserIdsByTeamId(TEAM_ID)).willReturn(candidates);

        facade.getRequestSummary(SCHEDULE_ID, USER_ID);

        InOrder order = inOrder(requestService, manageGate, roleService);
        order.verify(requestService).resolveScheduleScope(SCHEDULE_ID);
        order.verify(manageGate).requireViewOrConceal(eq(USER_ID), eq(TEAM_ID),
                eq(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND), any());
        order.verify(roleService).getMemberCandidateUserIdsByTeamId(TEAM_ID);
        order.verify(requestService).getRequestSummary(SCHEDULE_ID, candidates);
    }

    @Test
    @DisplayName("提出_scope解決→メンバー認可(SUPPORTER不可)→tx本体の順")
    void 提出_順序() {
        CreateShiftRequestRequest req = new CreateShiftRequestRequest(
                SCHEDULE_ID, null, LocalDate.of(2026, 3, 2), "PREFERRED", null);
        given(requestService.resolveScheduleScope(SCHEDULE_ID))
                .willReturn(SCOPE);

        facade.submitRequest(req, USER_ID);

        InOrder order = inOrder(requestService, manageGate);
        order.verify(requestService).resolveScheduleScope(SCHEDULE_ID);
        order.verify(manageGate).requireMemberOrConceal(USER_ID, TEAM_ID,
                ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, true);
        order.verify(requestService).submitRequest(req, USER_ID);
    }

    @Test
    @DisplayName("提出_認可拒否_tx本体（親行ロック・保存）に入らない")
    void 提出_拒否() {
        CreateShiftRequestRequest req = new CreateShiftRequestRequest(
                SCHEDULE_ID, null, LocalDate.of(2026, 3, 2), "PREFERRED", null);
        given(requestService.resolveScheduleScope(SCHEDULE_ID))
                .willReturn(SCOPE);
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(manageGate)
                .requireMemberOrConceal(any(), any(), any(), anyBoolean());

        assertThatThrownBy(() -> facade.submitRequest(req, USER_ID)).isInstanceOf(BusinessException.class);
        verify(requestService, never()).submitRequest(any(), any());
    }

    @Test
    @DisplayName("更新_scope解決→本人または管理者の認可(提出者を渡す)→本人なら本人の tx 本体の順")
    void 更新_順序() {
        UpdateShiftRequestRequest req = new UpdateShiftRequestRequest("AVAILABLE", null);
        given(requestService.resolveRequestScope(REQUEST_ID))
                .willReturn(new ShiftRequestService.RequestScope(TEAM_ID, OWNER_ID));

        facade.updateRequest(REQUEST_ID, req, OWNER_ID);

        InOrder order = inOrder(requestService, manageGate);
        order.verify(requestService).resolveRequestScope(REQUEST_ID);
        order.verify(manageGate).requireOwnerOrManageOrConceal(OWNER_ID, TEAM_ID, OWNER_ID,
                ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        order.verify(requestService).updateRequest(REQUEST_ID, req);
        verifyNoInteractions(adminInputService, auditLogService);
    }

    @Test
    @DisplayName("削除_scope解決→本人または管理者の認可(提出者を渡す)→本人なら本人の tx 本体の順")
    void 削除_順序() {
        given(requestService.resolveRequestScope(REQUEST_ID))
                .willReturn(new ShiftRequestService.RequestScope(TEAM_ID, OWNER_ID));

        facade.deleteRequest(REQUEST_ID, OWNER_ID);

        InOrder order = inOrder(requestService, manageGate);
        order.verify(requestService).resolveRequestScope(REQUEST_ID);
        order.verify(manageGate).requireOwnerOrManageOrConceal(OWNER_ID, TEAM_ID, OWNER_ID,
                ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        order.verify(requestService).deleteRequest(REQUEST_ID);
        verifyNoInteractions(adminInputService, auditLogService);
    }

    @Test
    @DisplayName("CMP-261204-2259 更新・削除_持ち主でない管理者は管理者入力の tx 本体→監査ログの順（本人の tx 本体は呼ばない）")
    void 更新削除_管理者入力() {
        UpdateShiftRequestRequest req = new UpdateShiftRequestRequest("AVAILABLE", null);
        given(requestService.resolveRequestScope(REQUEST_ID))
                .willReturn(new ShiftRequestService.RequestScope(TEAM_ID, OWNER_ID));
        ShiftRequestAdminInputService.AdminInputResult result = new ShiftRequestAdminInputService.AdminInputResult(
                null, REQUEST_ID, SCHEDULE_ID, TEAM_ID, OWNER_ID, null, java.time.LocalDate.of(2026, 3, 2),
                "PREFERRED", "AVAILABLE");
        given(adminInputService.update(REQUEST_ID, req, USER_ID)).willReturn(result);
        given(adminInputService.delete(REQUEST_ID, USER_ID)).willReturn(result);

        facade.updateRequest(REQUEST_ID, req, USER_ID);
        facade.deleteRequest(REQUEST_ID, USER_ID);

        InOrder order = inOrder(manageGate, adminInputService, auditLogService);
        order.verify(manageGate).requireOwnerOrManageOrConceal(USER_ID, TEAM_ID, OWNER_ID,
                ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        order.verify(adminInputService).update(REQUEST_ID, req, USER_ID);
        order.verify(auditLogService).recordSync(eq("SHIFT_REQUEST_ADMIN_UPDATED"), eq(USER_ID), eq(OWNER_ID),
                eq(TEAM_ID), isNull(), isNull(), isNull(), isNull(), any());
        order.verify(adminInputService).delete(REQUEST_ID, USER_ID);
        order.verify(auditLogService).recordSync(eq("SHIFT_REQUEST_ADMIN_DELETED"), eq(USER_ID), eq(OWNER_ID),
                eq(TEAM_ID), isNull(), isNull(), isNull(), isNull(), any());
        verify(requestService, never()).updateRequest(any(), any());
        verify(requestService, never()).deleteRequest(any());
    }

    @Test
    @DisplayName("CMP-261204-2259 管理者入力_管理操作の認可で拒否したら tx 本体も監査ログも呼ばない")
    void 管理者入力_拒否() {
        com.mannschaft.app.shift.dto.AdminShiftRequestInputRequest req =
                new com.mannschaft.app.shift.dto.AdminShiftRequestInputRequest(SCHEDULE_ID, OWNER_ID, null,
                        java.time.LocalDate.of(2026, 3, 2), "PREFERRED", null);
        given(requestService.resolveScheduleScope(SCHEDULE_ID))
                .willReturn(SCOPE);
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(manageGate)
                .requireManageOrConceal(any(), any(), any());

        assertThatThrownBy(() -> facade.submitAdminInput(req, USER_ID)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(adminInputService, auditLogService);
    }

    @Test
    @DisplayName("更新・削除_認可拒否_tx本体を呼ばない")
    void 更新削除_拒否() {
        given(requestService.resolveRequestScope(REQUEST_ID))
                .willReturn(new ShiftRequestService.RequestScope(TEAM_ID, OWNER_ID));
        doThrow(new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND)).when(manageGate)
                .requireOwnerOrManageOrConceal(any(), any(), any(), any());

        assertThatThrownBy(() -> facade.updateRequest(REQUEST_ID,
                new UpdateShiftRequestRequest("AVAILABLE", null), USER_ID)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> facade.deleteRequest(REQUEST_ID, USER_ID)).isInstanceOf(BusinessException.class);
        verify(requestService, never()).updateRequest(any(), any());
        verify(requestService, never()).deleteRequest(any());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SHIFT_003", "COMMON_002"})
    @DisplayName("CMP-261229-1304 AC-3 更新・削除_持ち主でない人を認可で拒否したら（不在と同一の 404 も閲覧だけの副部長の 403 も）、本人用・管理者入力用の tx 本体と監査ログへ入らず、scope 解決は各 EP で 1 回、門の例外をそのまま返す")
    void 更新削除_拒否は管理者入力と監査へ入らない(String code) {
        BusinessException denial = "SHIFT_003".equals(code)
                ? new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND)
                : new BusinessException(CommonErrorCode.COMMON_002);
        given(requestService.resolveRequestScope(REQUEST_ID))
                .willReturn(new ShiftRequestService.RequestScope(TEAM_ID, OWNER_ID));
        doThrow(denial).when(manageGate)
                .requireOwnerOrManageOrConceal(USER_ID, TEAM_ID, OWNER_ID, ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);

        assertThatThrownBy(() -> facade.updateRequest(REQUEST_ID,
                new UpdateShiftRequestRequest("FOO", null), USER_ID)).isSameAs(denial);
        assertThatThrownBy(() -> facade.deleteRequest(REQUEST_ID, USER_ID)).isSameAs(denial);

        verify(requestService, org.mockito.Mockito.times(2)).resolveRequestScope(REQUEST_ID);
        verify(manageGate, org.mockito.Mockito.times(2)).requireOwnerOrManageOrConceal(USER_ID, TEAM_ID, OWNER_ID,
                ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        verify(requestService, never()).updateRequest(any(), any());
        verify(requestService, never()).deleteRequest(any());
        verifyNoInteractions(adminInputService, auditLogService);
        org.mockito.Mockito.verifyNoMoreInteractions(requestService, manageGate);
    }
}
