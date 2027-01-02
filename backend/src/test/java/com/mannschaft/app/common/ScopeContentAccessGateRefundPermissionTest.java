package com.mannschaft.app.common;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 返金の書込み権限照会は既存の2判定へ引数・例外をそのまま渡す。 */
class ScopeContentAccessGateRefundPermissionTest {
    @Test void teamの指定権限を追加の在籍上限なしで委譲する() {
        var access = mock(AccessControlService.class);
        var gate = new ScopeContentAccessGate(access, null);
        gate.checkPermissionForWrite(7L, 9L, "TEAM", "MANAGE_RECRUITMENTS");
        verify(access).checkPermission(7L, 9L, "TEAM", "MANAGE_RECRUITMENTS");
        verifyNoMoreInteractions(access);
    }
    @Test void organizationの管理者または指定権限を同じ例外で委譲する() {
        var access = mock(AccessControlService.class);
        var gate = new ScopeContentAccessGate(access, null);
        var denied = new BusinessException(CommonErrorCode.COMMON_002);
        doThrow(denied).when(access).checkAdminOrHasPermission(7L, 9L, "ORGANIZATION", "MANAGE_RECRUITMENTS");
        assertThatThrownBy(() -> gate.checkAdminOrHasPermissionForWrite(7L, 9L, "ORGANIZATION", "MANAGE_RECRUITMENTS"))
                .isSameAs(denied);
        verify(access).checkAdminOrHasPermission(7L, 9L, "ORGANIZATION", "MANAGE_RECRUITMENTS");
        verifyNoMoreInteractions(access);
    }
}
