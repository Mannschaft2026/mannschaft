package com.mannschaft.app.shift;

import com.mannschaft.app.common.AccessControlService;

import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * 本物の {@code ShiftManageAccessGate} を、モックの {@link AccessControlService} の上に組む単体テストの補助（CMP-261224-1608）。
 *
 * <p>交代の承諾・承認/却下・取消の判定は、1 回の読み取りでまとめて返す API（{@link AccessControlService#resolveScopeManagerRole}・
 * {@link AccessControlService#findActiveMembershipRoleKinds}）を使う。各テストは従来どおり個別の判定（{@code isMember}・
 * {@code isSupporter}・{@code isAdminOrAbove}・{@code isAdmin}・{@code hasAdminOrPermissionInScope}）で事実を与えるので、
 * まとめて返す API の値を、本番の実装（{@code DefaultAccessControlService}）と同じ対応でそこから導く。テストの事実の与え方と期待は変えない。</p>
 */
public final class ShiftAccessControlMockSupport {

    private ShiftAccessControlMockSupport() {
    }

    /** {@code accessControlService}（Mockito のモック）に、まとめて返す API を個別の判定から導くスタブを入れる。 */
    public static void deriveCombinedReads(AccessControlService accessControlService) {
        lenient().when(accessControlService.resolveScopeManagerRole(any(), any(), any(), any())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Long scopeId = inv.getArgument(1);
            String scopeType = inv.getArgument(2);
            // 本番では hasAdminOrPermissionInScope が真なら isAdminOrAbove も真（許可は ADMIN・DEPUTY_ADMIN だけ）。テストが許可だけを
            // 与えている場合も許可として扱うため、許可を先に見る。
            if (accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType, inv.getArgument(3))) {
                return accessControlService.isAdmin(userId, scopeId, scopeType)
                        ? AccessControlService.ScopeManagerRole.ADMIN
                        : AccessControlService.ScopeManagerRole.PERMITTED_DEPUTY;
            }
            return accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                    ? AccessControlService.ScopeManagerRole.UNPERMITTED_DEPUTY
                    : AccessControlService.ScopeManagerRole.NONE;
        });
        lenient().when(accessControlService.findActiveMembershipRoleKinds(any(), any(), any())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Long scopeId = inv.getArgument(1);
            String scopeType = inv.getArgument(2);
            if (!accessControlService.isMember(userId, scopeId, scopeType)) {
                return Set.of();
            }
            return accessControlService.isSupporter(userId, scopeId, scopeType) ? Set.of("SUPPORTER") : Set.of("MEMBER");
        });
    }
}
