package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.role.security.BillingPermissionGroupGuard;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.role.entity.PermissionEntity;
import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import com.mannschaft.app.role.repository.PermissionGroupPermissionRepository;
import com.mannschaft.app.role.repository.PermissionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.argThat;

@ExtendWith(MockitoExtension.class)
@DisplayName("課金権限グループの自己昇格防止")
class BillingPermissionGroupGuardTest {

    @Mock
    private AccessControlService accessControlService;
    @Mock
    private PermissionRepository permissionRepository;
    @Mock
    private PermissionGroupPermissionRepository groupPermissionRepository;
    @Mock
    private AuditLogService auditLogService;

    @Test
    @DisplayName("通常権限だけの更新は既存の権限管理へ委ねる")
    void nonBillingMutation_isNotProtected() {
        var guard = guard();
        given(permissionRepository.findByIdIn(List.of(1L)))
                .willReturn(List.of(permission(1L, "MANAGE_SCHEDULES", PermissionEntity.Scope.TEAM)));

        assertThat(guard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.UPDATE,
                10L, 20L, "TEAM", 30L, List.of(), List.of(1L))).isFalse();

        verifyNoInteractions(accessControlService, auditLogService);
    }

    @Test
    @DisplayName("課金権限を含む作成は同一scopeのDEPUTY_ADMINを拒否し拒否監査を残す")
    void billingMutation_deputyIsDeniedAndAudited() {
        var guard = guard();
        given(permissionRepository.findByIdIn(List.of(2L)))
                .willReturn(List.of(permission(2L, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));
        given(accessControlService.isAdmin(10L, 20L, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> guard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.CREATE,
                10L, 20L, "TEAM", null, List.of(), List.of(2L)))
                .isInstanceOf(BusinessException.class);

        verify(auditLogService).record(eq("BILLING_PERMISSION_GROUP_DENIED"), eq(10L), eq(null),
                eq(20L), eq(null), eq(null), eq(null), eq(null),
                argThat(metadata -> metadata.contains("CREATE")
                        && metadata.contains("MANAGE_TEAM_BILLING")));
    }

    @Test
    @DisplayName("課金権限を含む更新は同一scopeの厳密ADMINだけを許可する")
    void billingMutation_adminIsAllowed() {
        var guard = guard();
        given(permissionRepository.findByIdIn(List.of(2L)))
                .willReturn(List.of(permission(2L, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));
        given(accessControlService.isAdmin(10L, 20L, "TEAM")).willReturn(true);

        assertThat(guard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.UPDATE,
                10L, 20L, "TEAM", 30L, List.of(2L), List.of())).isTrue();
    }

    @Test
    @DisplayName("課金権限グループの自己割当はADMIN本人でも拒否する")
    void billingAssignment_selfIsDenied() {
        var guard = guard();
        billingGroup(30L, 2L);

        assertThatThrownBy(() -> guard.authorizeAssignment(
                10L, 10L, 20L, "TEAM", List.of(), List.of(30L)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("課金権限グループは同一scopeのDEPUTY_ADMINだけへ割当できる")
    void billingAssignment_requiresDeputyRecipient() {
        var guard = guard();
        billingGroup(30L, 2L);
        given(accessControlService.isAdmin(10L, 20L, "TEAM")).willReturn(true);
        given(accessControlService.getRoleName(11L, 20L, "TEAM")).willReturn("ADMIN");

        assertThatThrownBy(() -> guard.authorizeAssignment(
                10L, 11L, 20L, "TEAM", List.of(), List.of(30L)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("同一scope ADMINからDEPUTY_ADMINへの課金権限割当は許可する")
    void billingAssignment_adminToDeputyIsAllowed() {
        var guard = guard();
        billingGroup(30L, 2L);
        given(accessControlService.isAdmin(10L, 20L, "TEAM")).willReturn(true);
        given(accessControlService.getRoleName(11L, 20L, "TEAM")).willReturn("DEPUTY_ADMIN");

        assertThat(guard.authorizeAssignment(
                10L, 11L, 20L, "TEAM", List.of(), List.of(30L))).isTrue();
        verify(auditLogService, never()).record(any(), anyLong(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("成功監査はcommit後だけ記録し変更前後の権限名を残す")
    void successAudit_isDeferredUntilCommitAndContainsPermissionDiff() {
        var guard = guard();
        given(permissionRepository.findByIdIn(List.of(2L)))
                .willReturn(List.of(permission(2L, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));
        TransactionSynchronizationManager.initSynchronization();
        try {
            guard.recordSuccess(BillingPermissionGroupGuard.Operation.UPDATE,
                    10L, 11L, 20L, "TEAM", 30L, List.of(2L), List.of());
            verifyNoInteractions(auditLogService);

            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(synchronization -> synchronization.afterCommit());

            verify(auditLogService).record(eq("BILLING_PERMISSION_GROUP_UPDATE"),
                    eq(10L), eq(11L), eq(20L), eq(null), eq(null), eq(null), eq(null),
                    argThat(metadata -> metadata.contains("MANAGE_TEAM_BILLING")
                            && metadata.contains("oldPermissions")
                            && metadata.contains("newPermissions")));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Codex指摘1: スコープ管理権限で先に拒否された課金グループの割当も受領者付きで拒否監査を残す")
    void assignmentDeniedBeforeGuard_billingGroupIsAudited() {
        var guard = guard();
        scopedGroups(20L, null, Map.of(30L, 2L));
        billingPermission(2L);

        guard.recordAssignmentDenied(10L, 99L, 20L, "TEAM", List.of(), List.of(30L));

        verify(auditLogService).record(eq("BILLING_PERMISSION_GROUP_DENIED"), eq(10L), eq(99L),
                eq(20L), eq(null), eq(null), eq(null), eq(null),
                argThat(metadata -> metadata.contains("ASSIGN")
                        && metadata.contains("\"newPermissions\":[\"MANAGE_TEAM_BILLING\"]")));
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("Codex指摘1: 課金グループの割当解除が先に拒否された場合も旧権限として拒否監査を残す")
    void unassignmentDeniedBeforeGuard_billingGroupIsAudited() {
        var guard = guard();
        scopedGroups(null, 20L, Map.of(30L, 2L));
        billingPermission(2L);

        guard.recordAssignmentDenied(10L, 99L, 20L, "ORGANIZATION", List.of(30L), List.of());

        verify(auditLogService).record(eq("BILLING_PERMISSION_GROUP_DENIED"), eq(10L), eq(99L),
                eq(null), eq(20L), eq(null), eq(null), eq(null),
                argThat(metadata -> metadata.contains("\"oldPermissions\":[\"MANAGE_TEAM_BILLING\"]")));
    }

    @Test
    @DisplayName("Codex指摘1: 課金権限を含まない割当の拒否は課金監査の対象外")
    void assignmentDeniedBeforeGuard_nonBillingGroupIsNotAudited() {
        var guard = guard();
        scopedGroups(20L, null, Map.of(31L, 1L));
        given(permissionRepository.findByIdIn(List.of(1L)))
                .willReturn(List.of(permission(1L, "MANAGE_SCHEDULES", PermissionEntity.Scope.TEAM)));

        guard.recordAssignmentDenied(10L, 99L, 20L, "TEAM", List.of(), List.of(31L));

        verifyNoInteractions(accessControlService, auditLogService);
    }

    @Test
    @DisplayName("Codex再検分2: 他スコープの課金グループIDを渡しても要求先スコープの監査に構成を残さない（スコープで絞って判定）")
    void assignmentDenied_otherScopeBillingGroupIsNotRecorded() {
        var guard = guard();
        // 要求先チーム 20 に属するグループは無い（40 は他チームの課金グループ）
        scopedGroups(20L, null, Map.of());

        guard.recordAssignmentDenied(10L, 99L, 20L, "TEAM", List.of(40L), List.of(40L));

        verify(groupPermissionRepository).findByGroupIdInAndScope(List.of(40L), 20L, null);
        verify(groupPermissionRepository, never()).findByGroupId(anyLong());
        verify(groupPermissionRepository, never()).findByGroupIdIn(anyCollection());
        verifyNoInteractions(auditLogService, accessControlService, permissionRepository);
    }

    @Test
    @DisplayName("Codex再検分3: 拒否監査の判定はグループ数によらず一括取得（グループ取得 1 回・権限取得 1 回）")
    void assignmentDenied_queriesAreConstantForManyGroups() {
        var guard = guard();
        scopedGroups(20L, null, Map.of(30L, 2L, 31L, 1L, 32L, 1L));
        given(permissionRepository.findByIdIn(org.mockito.ArgumentMatchers.anyList())).willReturn(List.of(
                permission(1L, "MANAGE_SCHEDULES", PermissionEntity.Scope.TEAM),
                permission(2L, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));

        guard.recordAssignmentDenied(10L, 99L, 20L, "TEAM", List.of(32L), List.of(30L, 31L, 33L, 34L));

        verify(groupPermissionRepository, times(1)).findByGroupIdInAndScope(anyCollection(), any(), any());
        verify(groupPermissionRepository, never()).findByGroupId(anyLong());
        verify(permissionRepository, times(1)).findByIdIn(org.mockito.ArgumentMatchers.anyList());
        verify(auditLogService).record(eq("BILLING_PERMISSION_GROUP_DENIED"), eq(10L), eq(99L),
                eq(20L), eq(null), eq(null), eq(null), eq(null),
                argThat(metadata -> metadata.contains("\"oldPermissions\":[\"MANAGE_SCHEDULES\"]")
                        && metadata.contains("\"newPermissions\":[\"MANAGE_SCHEDULES\",\"MANAGE_TEAM_BILLING\"]")));
    }

    @Test
    @DisplayName("Codex再検分3: 割当の課金判定もグループごとの単件取得をせず一括取得する")
    void authorizeAssignment_usesBulkGroupPermissionLookup() {
        var guard = guard();
        given(groupPermissionRepository.findByGroupIdIn(anyCollection())).willReturn(List.of());

        assertThat(guard.authorizeAssignment(10L, 11L, 20L, "TEAM", List.of(30L, 31L), List.of(32L, 33L)))
                .isFalse();

        verify(groupPermissionRepository, never()).findByGroupId(anyLong());
    }

    @Test
    @DisplayName("Codex再検分1: 入口で先に拒否された課金権限を含む作成も CREATE の拒否監査を残す")
    void createDeniedBeforeGuard_billingPermissionIsAudited() {
        var guard = guard();
        billingPermission(2L);

        guard.recordCreateDenied(10L, 20L, "TEAM", List.of(2L, 2L));

        verify(auditLogService).record(eq("BILLING_PERMISSION_GROUP_DENIED"), eq(10L), eq(null),
                eq(20L), eq(null), eq(null), eq(null), eq(null),
                argThat(metadata -> metadata.contains("\"operation\":\"CREATE\"")
                        && metadata.contains("\"newPermissions\":[\"MANAGE_TEAM_BILLING\"]")));
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("Codex再検分1: 課金権限を含まない作成の拒否は課金監査の対象外")
    void createDeniedBeforeGuard_nonBillingIsNotAudited() {
        var guard = guard();
        given(permissionRepository.findByIdIn(List.of(1L)))
                .willReturn(List.of(permission(1L, "MANAGE_SCHEDULES", PermissionEntity.Scope.TEAM)));

        guard.recordCreateDenied(10L, 20L, "ORGANIZATION", List.of(1L));

        verifyNoInteractions(accessControlService, auditLogService);
    }

    /** 要求先スコープ（teamId / organizationId）に属するグループ → 権限 ID（1 グループ 1 権限）を一括取得で返す。 */
    private void scopedGroups(Long teamId, Long organizationId, Map<Long, Long> groupToPermission) {
        given(groupPermissionRepository.findByGroupIdInAndScope(anyCollection(), eq(teamId), eq(organizationId)))
                .willAnswer(invocation -> {
                    java.util.Collection<Long> ids = invocation.getArgument(0);
                    return ids.stream().filter(groupToPermission::containsKey)
                            .map(id -> PermissionGroupPermissionEntity.builder()
                                    .groupId(id).permissionId(groupToPermission.get(id)).build())
                            .toList();
                });
    }

    private void billingPermission(Long permissionId) {
        given(permissionRepository.findByIdIn(List.of(permissionId)))
                .willReturn(List.of(permission(
                        permissionId, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));
    }

    private void billingGroup(Long groupId, Long permissionId) {
        given(groupPermissionRepository.findByGroupIdIn(anyCollection())).willAnswer(invocation -> {
            java.util.Collection<Long> ids = invocation.getArgument(0);
            return ids.contains(groupId)
                    ? List.of(PermissionGroupPermissionEntity.builder()
                            .groupId(groupId).permissionId(permissionId).build())
                    : List.of();
        });
        billingPermission(permissionId);
    }

    private PermissionEntity permission(Long id, String name, PermissionEntity.Scope scope) {
        return PermissionEntity.builder().id(id).name(name).displayName(name).scope(scope).build();
    }

    private BillingPermissionGroupGuard guard() {
        return new BillingPermissionGroupGuard(
                accessControlService, permissionRepository, groupPermissionRepository, auditLogService);
    }
}
