package com.mannschaft.app.role.event;

import com.mannschaft.app.role.service.RolePermissionCacheGenerationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-T: 一括退出の再発行イベント（世代は発行元で確定済み）では認可キャッシュ世代を重ねて進めない。
 */
@DisplayName("CMP-261124-0159 RolePermissionCacheMembershipListener 一括退出の再発行")
class RolePermissionCacheMembershipListenerBulkTest {

    @Test
    @DisplayName("permissionCacheGenerationAdvanced=true の REMOVED は世代更新を予約しない（トランザクション同期にも触れない）")
    void 確定済みの世代は進めない() {
        RolePermissionCacheGenerationService generations = mock(RolePermissionCacheGenerationService.class);
        RolePermissionCacheMembershipListener listener = new RolePermissionCacheMembershipListener(generations);

        // トランザクション同期が無い状態で呼ぶ: 予約しようとすれば registerSynchronization が IllegalStateException を投げる
        listener.onMembershipChanged(new MembershipChangedEvent(1L, "TEAM", 10L,
                MembershipChangedEvent.ChangeType.REMOVED, true));

        verifyNoInteractions(generations);
        assertThat(new MembershipChangedEvent(1L, "TEAM", 10L, MembershipChangedEvent.ChangeType.REMOVED)
                .permissionCacheGenerationAdvanced()).as("通常の所属変更は従来どおり世代を進める").isFalse();
    }
}
