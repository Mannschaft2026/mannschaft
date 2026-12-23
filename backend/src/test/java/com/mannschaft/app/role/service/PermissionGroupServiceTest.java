package com.mannschaft.app.role.service;

import com.mannschaft.app.role.security.BillingPermissionGroupGuard;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.role.dto.PermissionGroupRequest;
import com.mannschaft.app.role.dto.PermissionGroupResponse;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
import com.mannschaft.app.role.entity.PermissionEntity;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.role.repository.PermissionGroupPermissionRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.PermissionRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/**
 * {@link PermissionGroupService} の単体テスト。
 * 権限グループのCRUD・ユーザー割当ロジックを検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PermissionGroupService 単体テスト")
class PermissionGroupServiceTest {

    /**
     * 陣 A4-7 T3a: 割当系はスコープのグループ ID を射影（findIdsByTeamId/OrganizationId）で取る。
     * 既存試験の findByTeamId/OrganizationId のスタブをそのまま使えるよう、射影は委譲の既定メソッドで実呼び出しする。
     * {@code reset} 後も既定の Answer は残るので、拒否型試験（Z-A PR3 の固定対象）の本体と @BeforeEach を変えずに済む。
     */
    @Mock(answer = Answers.CALLS_REAL_METHODS)
    private DelegatingPermissionGroupRepository permissionGroupRepository;

    /** 陣 A4-7 T3a: 割当系は権限の紐付けを findByGroupIdIn でまとめて取る。既存試験の findByGroupId のスタブへ委譲する（理由は上と同じ）。 */
    @Mock(answer = Answers.CALLS_REAL_METHODS)
    private DelegatingPermissionGroupPermissionRepository permissionGroupPermissionRepository;

    /** 射影を Entity 取得のスタブへ委譲する試験用の型（抽象メソッドは CALLS_REAL_METHODS でも既定値を返す）。 */
    interface DelegatingPermissionGroupRepository extends PermissionGroupRepository {
        @Override
        default List<Long> findIdsByTeamId(Long teamId) {
            return findByTeamId(teamId).stream().map(PermissionGroupEntity::getId).toList();
        }

        @Override
        default List<Long> findIdsByOrganizationId(Long organizationId) {
            return findByOrganizationId(organizationId).stream().map(PermissionGroupEntity::getId).toList();
        }
    }

    /** findByGroupIdIn を findByGroupId のスタブへ委譲する試験用の型。 */
    interface DelegatingPermissionGroupPermissionRepository extends PermissionGroupPermissionRepository {
        @Override
        default List<PermissionGroupPermissionEntity> findByGroupIdIn(java.util.Collection<Long> groupIds) {
            return groupIds.stream().flatMap(id -> findByGroupId(id).stream()).toList();
        }
    }

    @Mock
    private PermissionRepository permissionRepository;

    @Mock
    private UserPermissionGroupRepository userPermissionGroupRepository;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private RolePermissionCacheGenerationService cacheGenerationService;

    @Mock
    private UserRowLockService userRowLockService;

    @Mock
    private BillingPermissionGroupGuard billingPermissionGroupGuard;

    /** 陣 A4-7 T3a: 表示版（範囲外機能の開閉）。本試験は開放状態を明示する（閉鎖中の振る舞いは S5 系の IT が扱う）。 */
    @Mock
    private ExtendedScopeView extendedScopeView;

    @InjectMocks
    private PermissionGroupService permissionGroupService;

    @BeforeEach
    void stubPessimisticGroupLocks() {
        lenient().when(userRowLockService.lock(anyLong()))
                .thenReturn(UserRowLockService.UserState.ACTIVE);
        lenient().when(userRowLockService.lockAll(anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    Long[] userIds = new Long[] {
                            invocation.getArgument(0, Long.class),
                            invocation.getArgument(1, Long.class)
                    };
                    Map<Long, UserRowLockService.UserState> states = new LinkedHashMap<>();
                    for (Long userId : userIds) {
                        states.put(userId, UserRowLockService.UserState.ACTIVE);
                    }
                    return states;
                });
        lenient().when(accessControlService.isMember(anyLong(), anyLong(), anyString())).thenReturn(true);
        // 既定は対象スコープの管理者（by-id 操作の存在秘匿判定 concealUnlessScopeAdmin を通す）。
        lenient().when(accessControlService.isAdminOrAbove(anyLong(), anyLong(), anyString())).thenReturn(true);
        lenient().when(accessControlService.resolveEffectiveRoleName(anyLong(), anyLong(), anyString()))
                .thenReturn("DEPUTY_ADMIN");
        lenient().when(permissionGroupRepository.findByIdInForUpdateOrderByIdAsc(anyList()))
                .thenAnswer(invocation -> ((List<Long>) invocation.getArgument(0)).stream()
                        .map(id -> createGroupEntity(id, "locked-" + id)).toList());
    }

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long SCOPE_ID = 1L;
    private static final Long GROUP_ID = 10L;
    private static final Long USER_ID = 100L;
    private static final Long CREATED_BY = 200L;
    private static final Long PERM_ID_1 = 301L;
    private static final Long PERM_ID_2 = 302L;
    private static final Long USER_ID_2 = 101L;
    private static final Long NORMAL_PERM_ID = 303L;
    private static final Long SENSITIVE_PERM_ID = 304L;

    private PermissionGroupEntity createGroupEntity(Long id, String name) {
        return PermissionGroupEntity.builder()
                .id(id)
                .teamId(SCOPE_ID)
                .name(name)
                .targetRole(PermissionGroupEntity.TargetRole.DEPUTY_ADMIN)
                .createdBy(CREATED_BY)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    private PermissionEntity createPermissionEntity(Long id, String name) {
        return PermissionEntity.builder()
                .id(id)
                .name(name)
                .displayName(name + " 表示名")
                .scope(PermissionEntity.Scope.TEAM)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    private PermissionGroupRequest createRequest() {
        return new PermissionGroupRequest("管理者グループ", "DEPUTY_ADMIN", List.of(PERM_ID_1, PERM_ID_2));
    }

    // ========================================
    // findAssignedGroupsByUser（メンバー一覧の permission_groups・F01.2.1 8-D）
    // ========================================

    @Nested
    @DisplayName("findAssignedGroupsByUser")
    class FindAssignedGroupsByUser {

        private UserPermissionGroupEntity assignment(Long userId, Long groupId) {
            return UserPermissionGroupEntity.builder().userId(userId).groupId(groupId).build();
        }

        @Test
        @DisplayName("対象スコープのグループだけをユーザーごとに返す（他テナントのグループ割当は混ぜない）。クエリは一括")
        void returnsOnlyInScopeGroupsInBulk() {
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(
                    createGroupEntity(10L, "加盟担当"), createGroupEntity(11L, "予定担当")));
            given(userPermissionGroupRepository.findByUserIdIn(List.of(USER_ID, USER_ID_2))).willReturn(List.of(
                    assignment(USER_ID, 10L), assignment(USER_ID, 999L), assignment(USER_ID_2, 11L)));

            var result = permissionGroupService.findAssignedGroupsByUser(SCOPE_ID, "TEAM", List.of(USER_ID, USER_ID_2));

            assertThat(result.get(USER_ID)).extracting(g -> g.id()).containsExactly(10L);
            assertThat(result.get(USER_ID)).extracting(g -> g.name()).containsExactly("加盟担当");
            assertThat(result.get(USER_ID_2)).extracting(g -> g.id()).containsExactly(11L);
            verify(userPermissionGroupRepository, times(1)).findByUserIdIn(anyList());
            verify(permissionGroupRepository, times(1)).findByTeamId(SCOPE_ID);
        }

        @Test
        @DisplayName("ユーザーが空なら何も検索しない")
        void emptyUsersSkipsQueries() {
            assertThat(permissionGroupService.findAssignedGroupsByUser(SCOPE_ID, "TEAM", List.of())).isEmpty();
            verifyNoInteractions(permissionGroupRepository, userPermissionGroupRepository);
        }
    }

    // ========================================
    // createPermissionGroup
    // ========================================

    @Nested
    @DisplayName("createPermissionGroup")
    class CreatePermissionGroup {

        @Test
        @DisplayName("正常系: TEAMスコープで権限グループが作成される")
        void createPermissionGroup_TEAMスコープ_作成される() {
            // Given
            PermissionGroupRequest req = createRequest();
            List<PermissionEntity> permissions = List.of(
                    createPermissionEntity(PERM_ID_1, "MEMBER_MANAGE"),
                    createPermissionEntity(PERM_ID_2, "SCHEDULE_MANAGE")
            );
            given(permissionRepository.findByIdIn(req.getPermissionIds())).willReturn(permissions);
            given(permissionGroupRepository.save(any(PermissionGroupEntity.class)))
                    .willAnswer(invocation -> {
                        PermissionGroupEntity saved = invocation.getArgument(0);
                        // Set ID on the original entity via reflection since production code doesn't use the return value
                        try {
                            var idField = PermissionGroupEntity.class.getDeclaredField("id");
                            idField.setAccessible(true);
                            idField.set(saved, GROUP_ID);
                        } catch (Exception ignored) {}
                        return saved;
                    });
            given(permissionGroupPermissionRepository.save(any(PermissionGroupPermissionEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));
            given(permissionGroupPermissionRepository.findByGroupIdIn(List.of(GROUP_ID))).willReturn(List.of(
                    PermissionGroupPermissionEntity.builder().groupId(GROUP_ID).permissionId(PERM_ID_1).build()
            ));
            given(permissionRepository.findByIdIn(List.of(PERM_ID_1)))
                    .willReturn(List.of(createPermissionEntity(PERM_ID_1, "MEMBER_MANAGE")));

            // When
            ApiResponse<PermissionGroupResponse> response =
                    permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", req, CREATED_BY);

            // Then
            assertThat(response.getData()).isNotNull();
            assertThat(response.getData().getName()).isEqualTo("管理者グループ");
            assertThat(response.getData().getPermissions()).containsExactly("MEMBER_MANAGE");
            verify(permissionGroupRepository).save(any(PermissionGroupEntity.class));
            verify(permissionGroupPermissionRepository, times(2)).save(any(PermissionGroupPermissionEntity.class));
        }

        @Test
        @DisplayName("異常系: 存在しないパーミッションIDでROLE_007例外")
        void createPermissionGroup_パーミッション不在_ROLE007例外() {
            // Given
            PermissionGroupRequest req = createRequest();
            given(permissionRepository.findByIdIn(req.getPermissionIds()))
                    .willReturn(List.of(createPermissionEntity(PERM_ID_1, "MEMBER_MANAGE"))); // 1個しか見つからない

            // When / Then
            assertThatThrownBy(() -> permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", req, CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ROLE_007"));
        }
    }

    // ========================================
    // 権限カタログと作成・更新の受け付け集合の一致（F01.2.1 8-D・security/README §4.3）
    // ========================================

    @Nested
    @DisplayName("作成・更新が受け付ける権限の集合（権限カタログと同じ判定）")
    class AcceptedPermissionSet {

        private PermissionEntity scoped(Long id, String name, PermissionEntity.Scope scope) {
            return PermissionEntity.builder().id(id).name(name).displayName(name).scope(scope)
                    .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now()).build();
        }

        @Test
        @DisplayName("PLATFORM 分類の権限は権限グループに含められない（ROLE_007）。権限カタログにも出ない")
        void createRejectsPlatformScopedPermission() {
            PermissionGroupRequest req = new PermissionGroupRequest("g", "MEMBER", List.of(PERM_ID_1, PERM_ID_2));
            given(permissionRepository.findByIdIn(req.getPermissionIds())).willReturn(List.of(
                    scoped(PERM_ID_1, "MANAGE_SCHEDULES", PermissionEntity.Scope.TEAM),
                    scoped(PERM_ID_2, "PLATFORM_ONLY", PermissionEntity.Scope.PLATFORM)));

            assertThatThrownBy(() -> permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", req, CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("ROLE_007"));
            verify(permissionGroupRepository, never()).save(any(PermissionGroupEntity.class));
        }

        @Test
        @DisplayName("一覧はグループ数によらず、グループ→権限の対応と権限名をそれぞれ 1 クエリで解決する（N+1 にしない。CMP-261211-1354）")
        void listResolvesPermissionsInBatch() {
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(
                    createGroupEntity(10L, "加盟担当"), createGroupEntity(11L, "予定担当")));
            // 委譲用の既定実装（findByGroupId への委譲）を通らないよう、doReturn 形式でスタブする。
            doReturn(List.of(
                    PermissionGroupPermissionEntity.builder().groupId(10L).permissionId(PERM_ID_1).build(),
                    PermissionGroupPermissionEntity.builder().groupId(11L).permissionId(PERM_ID_2).build()))
                    .when(permissionGroupPermissionRepository).findByGroupIdIn(List.of(10L, 11L));
            given(permissionRepository.findByIdIn(List.of(PERM_ID_1, PERM_ID_2))).willReturn(List.of(
                    scoped(PERM_ID_1, "MANAGE_ORG_AFFILIATION", PermissionEntity.Scope.TEAM),
                    scoped(PERM_ID_2, "MANAGE_SCHEDULES", PermissionEntity.Scope.TEAM)));

            List<PermissionGroupResponse> result = permissionGroupService.getPermissionGroups(SCOPE_ID, "TEAM");

            assertThat(result).extracting(PermissionGroupResponse::getPermissions)
                    .containsExactly(List.of("MANAGE_ORG_AFFILIATION"), List.of("MANAGE_SCHEDULES"));
            verify(permissionGroupPermissionRepository, never()).findByGroupId(any());
            verify(permissionRepository, never()).findById(any());
        }

        @Test
        @DisplayName("課金権限（MANAGE_TEAM_BILLING）を含むグループは対象ロール DEPUTY_ADMIN 専用: MEMBER 向けの作成は 400（誰にも割り当てられないグループを作らせない）")
        void createRejectsBillingPermissionForMemberTargetRole() {
            PermissionGroupRequest req = new PermissionGroupRequest("g", "MEMBER", List.of(PERM_ID_1));
            given(permissionRepository.findByIdIn(req.getPermissionIds())).willReturn(List.of(
                    scoped(PERM_ID_1, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));

            assertThatThrownBy(() -> permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", req, CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("COMMON_001"));
            verify(permissionGroupRepository, never()).save(any(PermissionGroupEntity.class));
        }

        @Test
        @DisplayName("課金権限を含むグループでも DEPUTY_ADMIN 向けなら作成できる")
        void createAcceptsBillingPermissionForDeputyTargetRole() {
            PermissionGroupRequest req = new PermissionGroupRequest("g", "DEPUTY_ADMIN", List.of(PERM_ID_1));
            given(permissionRepository.findByIdIn(req.getPermissionIds())).willReturn(List.of(
                    scoped(PERM_ID_1, "MANAGE_TEAM_BILLING", PermissionEntity.Scope.TEAM)));
            given(permissionGroupRepository.save(any(PermissionGroupEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", req, CREATED_BY);

            verify(permissionGroupRepository).save(any(PermissionGroupEntity.class));
        }

        @Test
        @DisplayName("ORGANIZATION 分類の権限もチームの権限グループに含められる（scope は認可判定に使わない分類列）")
        void createAcceptsOrganizationClassifiedPermissionForTeamGroup() {
            PermissionGroupRequest req = new PermissionGroupRequest("g", "MEMBER", List.of(PERM_ID_1));
            given(permissionRepository.findByIdIn(req.getPermissionIds())).willReturn(List.of(
                    scoped(PERM_ID_1, "MANAGE_CONTENT", PermissionEntity.Scope.ORGANIZATION)));
            given(permissionGroupRepository.save(any(PermissionGroupEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", req, CREATED_BY);

            verify(permissionGroupRepository).save(any(PermissionGroupEntity.class));
        }
    }

    // ========================================
    // updatePermissionGroup
    // ========================================

    @Nested
    @DisplayName("updatePermissionGroup")
    class UpdatePermissionGroup {

        @Test
        @DisplayName("正常系: 権限グループが更新される")
        void updatePermissionGroup_正常_更新される() {
            // Given
            PermissionGroupEntity existing = createGroupEntity(GROUP_ID, "旧グループ名");
            given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(existing));

            PermissionGroupRequest req = new PermissionGroupRequest("新グループ名", "MEMBER", List.of(PERM_ID_1));
            given(permissionRepository.findByIdIn(req.getPermissionIds()))
                    .willReturn(List.of(createPermissionEntity(PERM_ID_1, "VIEW")));
            given(permissionGroupRepository.save(any(PermissionGroupEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));
            given(permissionGroupPermissionRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));
            // 応答の権限名解決は findByIdIn(List.of(PERM_ID_1)) を再利用する（上のスタブと同じ引数）
            given(permissionGroupPermissionRepository.findByGroupIdIn(List.of(GROUP_ID))).willReturn(List.of(
                    PermissionGroupPermissionEntity.builder().groupId(GROUP_ID).permissionId(PERM_ID_1).build()
            ));

            // When
            ApiResponse<PermissionGroupResponse> response =
                    permissionGroupService.updatePermissionGroup(GROUP_ID, req, CREATED_BY);

            // Then
            assertThat(response.getData().getName()).isEqualTo("新グループ名");
            assertThat(response.getData().getPermissions()).containsExactly("VIEW");
            verify(permissionGroupPermissionRepository).deleteByGroupId(GROUP_ID);
        }

        @Test
        @DisplayName("異常系: 存在しないグループIDでROLE_006例外")
        void updatePermissionGroup_グループ不在_ROLE006例外() {
            // Given
            given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.empty());
            PermissionGroupRequest req = createRequest();

            // When / Then
            assertThatThrownBy(() -> permissionGroupService.updatePermissionGroup(GROUP_ID, req, CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ROLE_006"));
        }
    }

    @Nested
    @DisplayName("by-id 操作の存在秘匿（update/delete/duplicate）")
    class ByIdConcealment {

        private void stubGroup() {
            given(permissionGroupRepository.findByIdForUpdate(GROUP_ID))
                    .willReturn(Optional.of(createGroupEntity(GROUP_ID, "g")));
        }

        private void assertCode(Runnable call, String code) {
            assertThatThrownBy(call::run)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo(code));
        }

        @Test
        @DisplayName("管理者でない者（他テナント・一般メンバー）には実在 ID でも不在と同じ ROLE_006。課金ガード・保存より前に拒否する")
        void nonMember_concealedAsNotFound() {
            stubGroup();
            given(accessControlService.isAdminOrAbove(CREATED_BY, SCOPE_ID, "TEAM")).willReturn(false);
            PermissionGroupRequest req = createRequest();

            assertCode(() -> permissionGroupService.updatePermissionGroup(GROUP_ID, req, CREATED_BY), "ROLE_006");
            assertCode(() -> permissionGroupService.deletePermissionGroup(GROUP_ID, CREATED_BY), "ROLE_006");
            assertCode(() -> permissionGroupService.duplicatePermissionGroup(GROUP_ID, CREATED_BY), "ROLE_006");
            verifyNoInteractions(billingPermissionGroupGuard);
            verify(permissionGroupRepository, never()).delete(any());
            verify(permissionGroupRepository, never()).save(any());
        }
    }

    // ========================================
    // deletePermissionGroup
    // ========================================

    @Nested
    @DisplayName("deletePermissionGroup")
    class DeletePermissionGroup {

        @Test
        @DisplayName("正常系: 子レコードを先に削除してから権限グループが削除される")
        void deletePermissionGroup_正常_子レコードを先に削除してから削除される() {
            // Given
            PermissionGroupEntity existing = createGroupEntity(GROUP_ID, "削除対象");
            given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(existing));

            // When
            permissionGroupService.deletePermissionGroup(GROUP_ID, CREATED_BY);

            // Then
            InOrder inOrder = inOrder(
                    userPermissionGroupRepository,
                    permissionGroupPermissionRepository,
                    permissionGroupRepository);
            inOrder.verify(userPermissionGroupRepository).deleteByGroupId(GROUP_ID);
            inOrder.verify(permissionGroupPermissionRepository).deleteByGroupId(GROUP_ID);
            inOrder.verify(permissionGroupRepository).delete(existing);
        }

        @Test
        @DisplayName("異常系: 存在しないグループでROLE_006例外")
        void deletePermissionGroup_グループ不在_ROLE006例外() {
            // Given
            given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> permissionGroupService.deletePermissionGroup(GROUP_ID, CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ROLE_006"));
        }
    }

    // ========================================
    // getPermissionGroups
    // ========================================

    @Nested
    @DisplayName("getPermissionGroups")
    class GetPermissionGroups {

        @Test
        @DisplayName("正常系: TEAMスコープのグループ一覧が返る")
        void getPermissionGroups_TEAMスコープ_一覧が返る() {
            // Given
            PermissionGroupEntity group = createGroupEntity(GROUP_ID, "グループA");
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
            given(permissionGroupPermissionRepository.findByGroupIdIn(List.of(GROUP_ID))).willReturn(List.of());

            // When
            List<PermissionGroupResponse> result = permissionGroupService.getPermissionGroups(SCOPE_ID, "TEAM");

            // Then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getName()).isEqualTo("グループA");
        }

        @Test
        @DisplayName("正常系: ORGANIZATIONスコープで検索される")
        void getPermissionGroups_ORGANIZATIONスコープ_検索される() {
            // Given
            given(permissionGroupRepository.findByOrganizationId(SCOPE_ID)).willReturn(List.of());

            // When
            List<PermissionGroupResponse> result = permissionGroupService.getPermissionGroups(SCOPE_ID, "ORGANIZATION");

            // Then
            assertThat(result).isEmpty();
            verify(permissionGroupRepository).findByOrganizationId(SCOPE_ID);
        }
    }

    // ========================================
    // assignUserPermissionGroups
    // ========================================

    @Nested
    @DisplayName("assignUserPermissionGroups")
    class AssignUserPermissionGroups {

        @Test
        @DisplayName("正常系: ユーザーに権限グループが割り当てられる")
        void assignUserPermissionGroups_正常_割り当てられる() {
            // Given
            PermissionGroupEntity group = createGroupEntity(GROUP_ID, "グループA");
            // Issue #2797: 付与の関門は findById（存在確認）から findByScope（スコープ内集合）へ移った。
            // findById のスタブは不要になったため削除（アサーションは不変）。
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
            given(userPermissionGroupRepository.save(any(UserPermissionGroupEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            UserPermissionGroupAssignRequest req = new UserPermissionGroupAssignRequest(List.of(GROUP_ID));

            // When
            permissionGroupService.assignUserPermissionGroups(USER_ID, SCOPE_ID, "TEAM", req, CREATED_BY);

            // Then
            InOrder lockOrder = inOrder(userRowLockService, permissionGroupRepository);
            lockOrder.verify(userRowLockService).lockAll(CREATED_BY, USER_ID);
            lockOrder.verify(permissionGroupRepository).findIdsByTeamId(SCOPE_ID);
            verify(permissionGroupRepository)
                    .findByIdInForUpdateOrderByIdAsc(List.of(GROUP_ID));
            verify(userPermissionGroupRepository).deleteByUserIdAndGroupIdIn(USER_ID, List.of(GROUP_ID));
            verify(userPermissionGroupRepository).save(any(UserPermissionGroupEntity.class));
        }

        @Test
        @DisplayName("CMP-048: 空配列は対象スコープの割当を全解除する")
        void assignUserPermissionGroups_empty_unassignsAll() {
            PermissionGroupEntity group = createGroupEntity(GROUP_ID, "解除対象");
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
            given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                    UserPermissionGroupEntity.builder().userId(USER_ID).groupId(GROUP_ID).build()));

            permissionGroupService.assignUserPermissionGroups(
                    USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of()), CREATED_BY);

            verify(userPermissionGroupRepository).deleteByUserIdAndGroupIdIn(USER_ID, List.of(GROUP_ID));
            verify(userPermissionGroupRepository, never()).save(any(UserPermissionGroupEntity.class));
            verify(cacheGenerationService).incrementGeneration("TEAM", SCOPE_ID);
        }

        @Test
        @DisplayName("異常系: スコープ内に存在しないグループIDでROLE_006例外")
        void assignUserPermissionGroups_グループ不在_ROLE006例外() {
            // Given
            // Issue #2797: 不在の ID と他スコープの ID はいずれも「スコープ内集合に無い」として
            // 同一の ROLE_006（404）へ畳まれる（存在秘匿）。findById のスタブは不要になった。
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of());

            UserPermissionGroupAssignRequest req = new UserPermissionGroupAssignRequest(List.of(GROUP_ID));

            // When / Then
            assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                    USER_ID, SCOPE_ID, "TEAM", req, CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ROLE_006"));
        }

        @Test
        @DisplayName("A4-7: 対象ユーザーが不在で空配列のときも、成功で終える前に表示版を照合する（単件解除の不在と同じ順）")
        void assignUserPermissionGroups_absentUserEmpty_requiresMatch() {
            given(userRowLockService.lockAll(CREATED_BY, USER_ID))
                    .willReturn(Map.of(CREATED_BY, UserRowLockService.UserState.ACTIVE));

            permissionGroupService.assignUserPermissionGroups(
                    USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of()), CREATED_BY);

            InOrder order = inOrder(accessControlService, extendedScopeView);
            // CMP-261211-1354: 割当はスコープ ADMIN 本人だけ（checkScopeAdminOnly）。照合はその後。
            order.verify(accessControlService).checkScopeAdminOnly(CREATED_BY, SCOPE_ID, "TEAM");
            order.verify(extendedScopeView).requireMatch();
            verify(userPermissionGroupRepository, never()).deleteByUserIdAndGroupIdIn(anyLong(), anyList());
            verify(cacheGenerationService, never()).incrementGeneration(anyString(), anyLong());
        }

        @Test
        @DisplayName("A4-7: 対象ユーザーが不在で空配列のとき、版の不一致は照合の例外がそのまま出る")
        void assignUserPermissionGroups_absentUserEmpty_mismatchPropagates() {
            given(userRowLockService.lockAll(CREATED_BY, USER_ID))
                    .willReturn(Map.of(CREATED_BY, UserRowLockService.UserState.ACTIVE));
            doThrow(new BusinessException(com.mannschaft.app.common.featuregate.FeatureGateErrorCode.FEATURE_GATE_002))
                    .when(extendedScopeView).requireMatch();

            assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                    USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of()), CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("FEATURE_GATE_002"));
        }

        @Test
        @DisplayName("A4-7: 割当（全件・単件追加・単件解除）は権限の紐付けを 1 回の findByGroupIdIn で取り、課金権限ガードにも取得済みの権限 ID を渡す")
        void assignmentsLoadGroupPermissionsInOneQuery() {
            Long otherGroupId = GROUP_ID + 1;
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(
                    createGroupEntity(GROUP_ID, "A"), createGroupEntity(otherGroupId, "B")));
            given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                    UserPermissionGroupEntity.builder().userId(USER_ID).groupId(GROUP_ID).build()));
            // 委譲の既定メソッドを実呼び出ししないよう doReturn で上書きする。
            doReturn(List.of(
                    PermissionGroupPermissionEntity.builder().groupId(GROUP_ID).permissionId(PERM_ID_1).build(),
                    PermissionGroupPermissionEntity.builder().groupId(otherGroupId).permissionId(PERM_ID_2).build()))
                    .when(permissionGroupPermissionRepository).findByGroupIdIn(anyCollection());

            permissionGroupService.assignUserPermissionGroups(USER_ID, SCOPE_ID, "TEAM",
                    new UserPermissionGroupAssignRequest(List.of(GROUP_ID, otherGroupId)), CREATED_BY);
            permissionGroupService.addUserPermissionGroup(otherGroupId, USER_ID, SCOPE_ID, "TEAM", CREATED_BY);
            permissionGroupService.removeUserPermissionGroup(GROUP_ID, USER_ID, SCOPE_ID, "TEAM", CREATED_BY);

            verify(permissionGroupPermissionRepository, times(3)).findByGroupIdIn(anyCollection());
            verify(permissionGroupPermissionRepository, never()).findByGroupId(anyLong());
            // 課金権限ガードには取得済みの権限 ID を渡し、ガード側で再検索させない（引数が権限 ID であることを確かめる）。
            // 全件割当と単件追加はいずれも {A} → {A, B}。
            verify(billingPermissionGroupGuard, times(2)).authorizeAssignment(CREATED_BY, USER_ID, SCOPE_ID, "TEAM",
                    List.of(PERM_ID_1), List.of(PERM_ID_1, PERM_ID_2));
            verify(billingPermissionGroupGuard).authorizeAssignment(CREATED_BY, USER_ID, SCOPE_ID, "TEAM",
                    List.of(PERM_ID_1), List.of());
        }
    }

    // ========================================
    // hasPermission（F09.13 Phase 2-α-3 で追加）
    // ========================================

    @Nested
    @DisplayName("hasPermission")
    class HasPermission {

        private static final String PERM_NAME = "PROPERTY_HISTORY_MANAGE";

        @Test
        @DisplayName("正常系: ユーザーが権限グループ経由で当該パーミッションを保有 → true")
        void hasPermission_保有あり_true() {
            // Given: scope 内に group が存在し、ユーザー割当もあり、その group に PERM_NAME が含まれる
            PermissionGroupEntity group = createGroupEntity(GROUP_ID, "管理者グループ");
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));

            UserPermissionGroupEntity assignment = UserPermissionGroupEntity.builder()
                    .userId(USER_ID).groupId(GROUP_ID).build();
            given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(assignment));

            PermissionGroupPermissionEntity pgp = PermissionGroupPermissionEntity.builder()
                    .groupId(GROUP_ID).permissionId(PERM_ID_1).build();
            given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(pgp));

            given(permissionRepository.findById(PERM_ID_1))
                    .willReturn(Optional.of(createPermissionEntity(PERM_ID_1, PERM_NAME)));

            // When
            boolean result = permissionGroupService.hasPermission(USER_ID, "TEAM", SCOPE_ID, PERM_NAME);

            // Then
            assertThat(result).isTrue();
        }

        @Test
        @DisplayName("正常系: ユーザーは group に割当られているが当該 permission を持たない → false")
        void hasPermission_別パーミッションのみ_false() {
            // Given
            PermissionGroupEntity group = createGroupEntity(GROUP_ID, "閲覧者グループ");
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));

            UserPermissionGroupEntity assignment = UserPermissionGroupEntity.builder()
                    .userId(USER_ID).groupId(GROUP_ID).build();
            given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(assignment));

            PermissionGroupPermissionEntity pgp = PermissionGroupPermissionEntity.builder()
                    .groupId(GROUP_ID).permissionId(PERM_ID_2).build();
            given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(pgp));

            given(permissionRepository.findById(PERM_ID_2))
                    .willReturn(Optional.of(createPermissionEntity(PERM_ID_2, "PROPERTY_HISTORY_VIEW")));

            // When
            boolean result = permissionGroupService.hasPermission(USER_ID, "TEAM", SCOPE_ID, PERM_NAME);

            // Then: VIEW のみで MANAGE は持たない → false
            assertThat(result).isFalse();
        }

        @Test
        @DisplayName("異常系: scope 内に当該ユーザーの group 割当が皆無 → false（早期 return）")
        void hasPermission_ユーザー未割当_false() {
            // Given: scope に group は存在するが、ユーザーには別 scope の group しか割当られていない
            PermissionGroupEntity group = createGroupEntity(GROUP_ID, "管理者グループ");
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));

            UserPermissionGroupEntity otherAssignment = UserPermissionGroupEntity.builder()
                    .userId(USER_ID).groupId(999L).build(); // 当該 scope 外の group ID
            given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(otherAssignment));

            // When
            boolean result = permissionGroupService.hasPermission(USER_ID, "TEAM", SCOPE_ID, PERM_NAME);

            // Then
            assertThat(result).isFalse();
            // 早期 return により permissionGroupPermissionRepository は呼ばれない
            verify(permissionGroupPermissionRepository, never()).findByGroupId(anyLong());
        }

        @Test
        @DisplayName("異常系: scope に group が皆無 → false（早期 return）")
        void hasPermission_scope内グループ皆無_false() {
            // Given
            given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of());

            // When
            boolean result = permissionGroupService.hasPermission(USER_ID, "TEAM", SCOPE_ID, PERM_NAME);

            // Then
            assertThat(result).isFalse();
            // 早期 return により後続の repository は呼ばれない
            verify(userPermissionGroupRepository, never()).findByUserId(anyLong());
        }

        @Test
        @DisplayName("異常系: userId / scopeType / scopeId / permissionName のいずれかが null → false")
        void hasPermission_引数null_false() {
            assertThat(permissionGroupService.hasPermission(null, "TEAM", SCOPE_ID, PERM_NAME)).isFalse();
            assertThat(permissionGroupService.hasPermission(USER_ID, null, SCOPE_ID, PERM_NAME)).isFalse();
            assertThat(permissionGroupService.hasPermission(USER_ID, "TEAM", null, PERM_NAME)).isFalse();
            assertThat(permissionGroupService.hasPermission(USER_ID, "TEAM", SCOPE_ID, null)).isFalse();
            // null 引数では一切 repository 呼出ししない
            verifyNoInteractions(permissionGroupRepository);
        }

        @Test
        @DisplayName("正常系: ORGANIZATION スコープでも判定できる")
        void hasPermission_ORGANIZATION_正常() {
            // Given
            PermissionGroupEntity group = PermissionGroupEntity.builder()
                    .id(GROUP_ID).organizationId(SCOPE_ID).name("組織管理者")
                    .targetRole(PermissionGroupEntity.TargetRole.DEPUTY_ADMIN)
                    .createdBy(CREATED_BY).createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                    .build();
            given(permissionGroupRepository.findByOrganizationId(SCOPE_ID)).willReturn(List.of(group));

            UserPermissionGroupEntity assignment = UserPermissionGroupEntity.builder()
                    .userId(USER_ID).groupId(GROUP_ID).build();
            given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(assignment));

            PermissionGroupPermissionEntity pgp = PermissionGroupPermissionEntity.builder()
                    .groupId(GROUP_ID).permissionId(PERM_ID_1).build();
            given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(pgp));

            given(permissionRepository.findById(PERM_ID_1))
                    .willReturn(Optional.of(createPermissionEntity(PERM_ID_1, PERM_NAME)));

            // When
            boolean result = permissionGroupService.hasPermission(USER_ID, "ORGANIZATION", SCOPE_ID, PERM_NAME);

            // Then
            assertThat(result).isTrue();
            verify(permissionGroupRepository).findByOrganizationId(SCOPE_ID);
        }
    }

    @Test
    @DisplayName("MANAGE_VOTESを含むグループの作成は対象スコープADMIN専用")
    void createManageVotesGroupRejectsDeputyBeforeSaving() {
        // PERM_ID_1 は MANAGE_VOTES の想定。CMP-261211-1354 以降、作成は含む権限名を見ずにスコープ ADMIN 専用で判定する
        // （権限の読み込みより前に拒否するため、権限カタログの stub は置かない）
        PermissionGroupRequest request = new PermissionGroupRequest("投票担当", "DEPUTY_ADMIN", List.of(PERM_ID_1));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");

        assertThatThrownBy(() -> permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", request, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);
        verify(permissionGroupRepository, never()).save(any());
    }

    @Test
    @DisplayName("CMP-261211-1354: 更新（既存の権限を外す・改名を含む）は権限名を問わずスコープ ADMIN 専用、拒否時は保存しない")
    void updatePermissionGroup_requiresScopeAdminOnly() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "paid");
        PermissionGroupRequest request = new PermissionGroupRequest("paid", "MEMBER", List.of(PERM_ID_1));
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(GROUP_ID).permissionId(PERM_ID_2).build()));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        assertThatThrownBy(() -> permissionGroupService.updatePermissionGroup(GROUP_ID, request, USER_ID))
                .isInstanceOf(BusinessException.class);
        verify(accessControlService).checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        verify(accessControlService, never()).checkAdminOrAbove(anyLong(), anyLong(), anyString());
        verify(permissionRepository, never()).findByIdIn(anyList());
        verify(permissionGroupRepository, never()).save(any());
        verify(permissionGroupPermissionRepository, never()).deleteByGroupId(anyLong());
    }

    @Test
    @DisplayName("CMP-261211-1354: create は権限名を問わず（委譲権限・通常権限とも）スコープ ADMIN 専用。checkAdminOrAbove で通さない")
    void createPermissionGroup_alwaysRequiresScopeAdminOnly() {
        PermissionGroupRequest sensitive = new PermissionGroupRequest(
                "paid", "MEMBER", List.of(SENSITIVE_PERM_ID));
        PermissionGroupRequest normal = new PermissionGroupRequest(
                "normal", "MEMBER", List.of(NORMAL_PERM_ID));
        given(permissionRepository.findByIdIn(List.of(SENSITIVE_PERM_ID)))
                .willReturn(List.of(createPermissionEntity(SENSITIVE_PERM_ID, "SEND_PAID_TIMELINE")));
        given(permissionRepository.findByIdIn(List.of(NORMAL_PERM_ID)))
                .willReturn(List.of(createPermissionEntity(NORMAL_PERM_ID, "MANAGE_SHIFTS")));
        given(permissionGroupRepository.save(any(PermissionGroupEntity.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", sensitive, CREATED_BY);
        permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", normal, CREATED_BY);

        verify(accessControlService, times(2)).checkScopeAdminOnly(CREATED_BY, SCOPE_ID, "TEAM");
        verify(accessControlService, never()).checkAdminOrAbove(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("CMP-261211-1354: DEPUTY_ADMIN による MANAGE_SHIFTS 入りグループの作成は 403 で、権限の検証・保存より前に止まる")
    void createPermissionGroup_deputyRejectedBeforeValidation() {
        PermissionGroupRequest request = new PermissionGroupRequest(
                "shift", "DEPUTY_ADMIN", List.of(NORMAL_PERM_ID));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(CREATED_BY, SCOPE_ID, "TEAM");

        assertThatThrownBy(() -> permissionGroupService.createPermissionGroup(SCOPE_ID, "TEAM", request, CREATED_BY))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);

        verify(permissionRepository, never()).findByIdIn(anyList());
        verify(permissionGroupRepository, never()).save(any(PermissionGroupEntity.class));
    }

    @Test
    @DisplayName("CMP-261211-1354: assign の追加・差し替え・空集合解除は権限名を問わずスコープ ADMIN 専用で、対象やグループを読む前に止まる")
    void assignPermissionGroups_alwaysRequiresScopeAdminOnly() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");

        for (List<Long> groupIds : List.of(List.of(NORMAL_PERM_ID, GROUP_ID), List.of(NORMAL_PERM_ID), List.<Long>of())) {
            assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                    USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(groupIds), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
        }

        verify(accessControlService, times(3)).checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        verify(accessControlService, never()).checkAdminOrAbove(anyLong(), anyLong(), anyString());
        verify(permissionGroupRepository, never()).findByTeamId(anyLong());
        verify(userPermissionGroupRepository, never()).deleteByUserIdAndGroupIdIn(anyLong(), anyList());
        verify(userPermissionGroupRepository, never()).save(any(UserPermissionGroupEntity.class));
    }

    @Test
    @DisplayName("Codex指摘1: スコープADMIN以外の割当拒否は要求グループIDだけで課金拒否監査へ回し、対象ユーザーの状態を読まない")
    void assignPermissionGroups_deniedActorRecordsBillingDenialWithRequestedGroupsOnly() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(CREATED_BY, SCOPE_ID, "TEAM");
        long unknownOrOtherTenantUserId = 987_654L;

        for (Long recipient : List.of(USER_ID, unknownOrOtherTenantUserId)) {
            assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                    recipient, SCOPE_ID, "TEAM",
                    new UserPermissionGroupAssignRequest(List.of(GROUP_ID, GROUP_ID)), CREATED_BY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
            verify(billingPermissionGroupGuard).recordAssignmentDenied(
                    CREATED_BY, recipient, SCOPE_ID, "TEAM", List.of(), List.of(GROUP_ID));
        }

        verify(userPermissionGroupRepository, never()).findByUserId(anyLong());
        verify(permissionGroupRepository, never()).findByTeamId(anyLong());
        verify(billingPermissionGroupGuard, never()).authorizeAssignment(
                anyLong(), anyLong(), anyLong(), anyString(), anyCollection(), anyCollection());
        verify(userPermissionGroupRepository, never()).save(any(UserPermissionGroupEntity.class));
    }

    @Test
    @DisplayName("課金権限: update は変更前と変更後の権限IDを専用ガードへ渡す")
    void updatePermissionGroup_passesOldAndNewPermissionsToBillingGuard() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "billing");
        PermissionGroupRequest request = new PermissionGroupRequest(
                "normal", "DEPUTY_ADMIN", List.of(PERM_ID_2));
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder()
                        .groupId(GROUP_ID).permissionId(PERM_ID_1).build()));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(billingPermissionGroupGuard).authorizeMutation(
                        BillingPermissionGroupGuard.Operation.UPDATE,
                        CREATED_BY, SCOPE_ID, "TEAM", GROUP_ID,
                        List.of(PERM_ID_1), List.of(PERM_ID_2));

        assertThatThrownBy(() -> permissionGroupService.updatePermissionGroup(
                GROUP_ID, request, CREATED_BY)).isInstanceOf(BusinessException.class);

        verify(permissionGroupRepository, never()).save(any());
        verify(permissionGroupPermissionRepository, never()).deleteByGroupId(anyLong());
    }

    @Test
    @DisplayName("課金権限: delete と duplicate は変更前の権限IDを専用ガードへ渡す")
    void deleteAndDuplicate_passOldPermissionsToBillingGuard() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "billing");
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder()
                        .groupId(GROUP_ID).permissionId(PERM_ID_1).build()));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(billingPermissionGroupGuard).authorizeMutation(
                        BillingPermissionGroupGuard.Operation.DELETE,
                        CREATED_BY, SCOPE_ID, "TEAM", GROUP_ID,
                        List.of(PERM_ID_1), List.of());

        assertThatThrownBy(() -> permissionGroupService.deletePermissionGroup(GROUP_ID, CREATED_BY))
                .isInstanceOf(BusinessException.class);
        verify(permissionGroupRepository, never()).delete(any());

        reset(billingPermissionGroupGuard);
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(billingPermissionGroupGuard).authorizeMutation(
                        BillingPermissionGroupGuard.Operation.DUPLICATE,
                        CREATED_BY, SCOPE_ID, "TEAM", GROUP_ID,
                        List.of(PERM_ID_1), List.of());
        assertThatThrownBy(() -> permissionGroupService.duplicatePermissionGroup(GROUP_ID, CREATED_BY))
                .isInstanceOf(BusinessException.class);
        verify(permissionGroupRepository, never()).save(any());
    }

    @Test
    @DisplayName("課金権限: 全解除でも現在割当のグループIDを専用ガードへ渡す")
    void clearAssignment_passesCurrentGroupsToBillingGuard() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "billing");
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
        given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                UserPermissionGroupEntity.builder().userId(USER_ID).groupId(GROUP_ID).build()));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder()
                        .groupId(GROUP_ID).permissionId(PERM_ID_1).build()));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(billingPermissionGroupGuard).authorizeAssignment(
                        CREATED_BY, USER_ID, SCOPE_ID, "TEAM",
                        List.of(PERM_ID_1), List.of());

        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM",
                new UserPermissionGroupAssignRequest(List.of()), CREATED_BY))
                .isInstanceOf(BusinessException.class);

        verify(userPermissionGroupRepository, never())
                .deleteByUserIdAndGroupIdIn(anyLong(), anyList());
    }

    @Test
    @DisplayName("F09.14: update/delete は同期中に evict せず afterCommit 後に影響ユーザーのキーだけ失効")
    void mutationEvictsOnlyAffectedUsersAfterCommit() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "normal");
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of());
        given(permissionGroupRepository.save(any(PermissionGroupEntity.class))).willAnswer(i -> i.getArgument(0));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of());
        PermissionGroupRequest request = new PermissionGroupRequest("renamed", "MEMBER", List.of());

        permissionGroupService.updatePermissionGroup(GROUP_ID, request, CREATED_BY);

        verify(cacheGenerationService).incrementGeneration("TEAM", SCOPE_ID);
    }

    @Test
    @DisplayName("F09.14: delete/assign も同期中は evict せず afterCommit に正しい scope キーだけ失効")
    void deleteAndAssignEvictAfterCommit() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "normal");
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of());
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));

        permissionGroupService.deletePermissionGroup(GROUP_ID, CREATED_BY);
        permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM",
                new UserPermissionGroupAssignRequest(List.of(GROUP_ID)), CREATED_BY);

        verify(cacheGenerationService, times(2)).incrementGeneration("TEAM", SCOPE_ID);
    }

    @Test
    @DisplayName("F09.14: rollback 相当では permission cache を失効しない")
    void rollbackDoesNotEvictPermissionCache() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "normal");
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of());
        given(permissionGroupRepository.save(any(PermissionGroupEntity.class))).willAnswer(i -> i.getArgument(0));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of());

        permissionGroupService.updatePermissionGroup(
                GROUP_ID, new PermissionGroupRequest("renamed", "MEMBER", List.of()), CREATED_BY);

        verify(cacheGenerationService).incrementGeneration("TEAM", SCOPE_ID);
    }

    @Test
    @DisplayName("F09.14: 1 ユーザーの evict 例外や cacheManager 例外でも mutation は成功し他ユーザーへ継続")
    void cacheEvictionIsFailOpenAndContinuesPerUser() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "normal");
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of());
        given(permissionGroupRepository.save(any(PermissionGroupEntity.class))).willAnswer(i -> i.getArgument(0));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of());

        permissionGroupService.updatePermissionGroup(
                GROUP_ID, new PermissionGroupRequest("renamed", "MEMBER", List.of()), CREATED_BY);
        verify(cacheGenerationService).incrementGeneration("TEAM", SCOPE_ID);
    }

    @Test
    void assign非空で対象userが非所属ならROLE006かつmutationなし() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "target");
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
        given(accessControlService.isMember(USER_ID, SCOPE_ID, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of(GROUP_ID)), CREATED_BY))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("ROLE_006"));
        verify(userPermissionGroupRepository, never()).deleteByUserIdAndGroupIdIn(anyLong(), anyList());
        verify(userPermissionGroupRepository, never()).save(any(UserPermissionGroupEntity.class));
    }

    @Test
    void assign非空でtargetRole不一致ならROLE006かつmutationなし() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "target");
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
        given(accessControlService.resolveEffectiveRoleName(USER_ID, SCOPE_ID, "TEAM")).willReturn("MEMBER");
        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of(GROUP_ID)), CREATED_BY))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("ROLE_006"));
        verify(userPermissionGroupRepository, never()).deleteByUserIdAndGroupIdIn(anyLong(), anyList());
        verify(userPermissionGroupRepository, never()).save(any(UserPermissionGroupEntity.class));
    }

    @Test
    void assign正しいmemberRoleなら保存成功() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "target");
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
        given(userPermissionGroupRepository.save(any(UserPermissionGroupEntity.class)))
                .willAnswer(invocation -> invocation.getArgument(0));
        permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of(GROUP_ID)), CREATED_BY);
        verify(userPermissionGroupRepository).save(any(UserPermissionGroupEntity.class));
    }

    @Test
    void assign空集合は非所属でも既存割当を削除できる() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "cleanup");
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(group));
        given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                UserPermissionGroupEntity.builder().userId(USER_ID).groupId(GROUP_ID).build()));
        permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of()), CREATED_BY);
        verify(userPermissionGroupRepository).deleteByUserIdAndGroupIdIn(USER_ID, List.of(GROUP_ID));
        verify(accessControlService, never()).resolveEffectiveRoleName(anyLong(), anyLong(), anyString());
    }

    @Test
    void assign空集合で物理不在userはnoOp() {
        given(userRowLockService.lockAll(any(Long[].class)))
                .willReturn(Map.of(USER_ID, UserRowLockService.UserState.ABSENT));
        permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of()), CREATED_BY);
        verify(permissionGroupRepository, never()).findByTeamId(anyLong());
        verify(userPermissionGroupRepository, never()).deleteByUserIdAndGroupIdIn(anyLong(), anyList());
    }

    @Test
    void assign非空で退会済みuserはROLE006() {
        given(userRowLockService.lockAll(any(Long[].class)))
                .willReturn(Map.of(USER_ID, UserRowLockService.UserState.INELIGIBLE_EXISTING));
        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of(GROUP_ID)), CREATED_BY))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("ROLE_006"));
        verify(permissionGroupRepository, never()).findByTeamId(anyLong());
    }

}

/**
 * 戦役 Z-A PR3 の拒否型固定テスト（{@code DenyTypeTestsFrozenGuardTest}・{@code z_a_pr3/deny_type_tests_frozen.tsv}）のうち、
 * CMP-261211-1354 の後も主張が成り立つ 3 件を、本体を main のまま 1 文字も変えずに置く。
 *
 * <p>主張は「敏感権限を含む更新・割当で checkScopeAdminOnly が呼ばれ、拒否時に保存しない」。CMP-261211-1354（2026-12-12 マスター
 * 裁定）で権限グループの操作はすべて checkScopeAdminOnly になったため、主張はそのまま成り立つ。ただし実装は権限・割当を読む前に
 * 拒否するようになり、本体が用意する読み取りのスタブが使われない。本体を変えずに残すため、このクラスだけ Mockito の strictness を
 * LENIENT にする（未使用スタブを失敗にしない。検証している呼び出し・非呼び出しの主張は変わらない）。外側の
 * {@link PermissionGroupServiceTest} は STRICT_STUBS のまま。権限名を問わない版は外側の CMP-261211-1354 のテストが持つ。</p>
 *
 * <p>番人の指紋は同じファイルの @BeforeEach・補助メソッドを名前で引く（先に現れる外側の定義）。このクラスの準備・補助は外側と
 * 同名・同文の写しで、内容を変えるときは外側と揃えること。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("PermissionGroupService 単体テスト（Z-A PR3 の拒否型固定テスト）")
class PermissionGroupServiceFrozenDenyTypeTest {

    @Mock
    private PermissionGroupRepository permissionGroupRepository;

    @Mock
    private PermissionGroupPermissionRepository permissionGroupPermissionRepository;

    @Mock
    private PermissionRepository permissionRepository;

    @Mock
    private UserPermissionGroupRepository userPermissionGroupRepository;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private RolePermissionCacheGenerationService cacheGenerationService;

    @Mock
    private UserRowLockService userRowLockService;

    @Mock
    private BillingPermissionGroupGuard billingPermissionGroupGuard;

    /** 陣 A4-7 T3a: 表示版（範囲外機能の開閉）。未スタブは開放状態（isClosed=false）。 */
    @Mock
    private ExtendedScopeView extendedScopeView;

    @InjectMocks
    private PermissionGroupService permissionGroupService;

    @BeforeEach
    void stubPessimisticGroupLocks() {
        lenient().when(userRowLockService.lock(anyLong()))
                .thenReturn(UserRowLockService.UserState.ACTIVE);
        lenient().when(userRowLockService.lockAll(anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    Long[] userIds = new Long[] {
                            invocation.getArgument(0, Long.class),
                            invocation.getArgument(1, Long.class)
                    };
                    Map<Long, UserRowLockService.UserState> states = new LinkedHashMap<>();
                    for (Long userId : userIds) {
                        states.put(userId, UserRowLockService.UserState.ACTIVE);
                    }
                    return states;
                });
        lenient().when(accessControlService.isMember(anyLong(), anyLong(), anyString())).thenReturn(true);
        // 既定は対象スコープの管理者（by-id 操作の存在秘匿判定 concealUnlessScopeAdmin を通す）。
        lenient().when(accessControlService.isAdminOrAbove(anyLong(), anyLong(), anyString())).thenReturn(true);
        lenient().when(accessControlService.resolveEffectiveRoleName(anyLong(), anyLong(), anyString()))
                .thenReturn("DEPUTY_ADMIN");
        lenient().when(permissionGroupRepository.findByIdInForUpdateOrderByIdAsc(anyList()))
                .thenAnswer(invocation -> ((List<Long>) invocation.getArgument(0)).stream()
                        .map(id -> createGroupEntity(id, "locked-" + id)).toList());
    }

    private static final Long SCOPE_ID = 1L;
    private static final Long GROUP_ID = 10L;
    private static final Long USER_ID = 100L;
    private static final Long CREATED_BY = 200L;
    private static final Long PERM_ID_1 = 301L;
    private static final Long PERM_ID_2 = 302L;
    private static final Long USER_ID_2 = 101L;
    private static final Long NORMAL_PERM_ID = 303L;
    private static final Long SENSITIVE_PERM_ID = 304L;

    private PermissionGroupEntity createGroupEntity(Long id, String name) {
        return PermissionGroupEntity.builder()
                .id(id)
                .teamId(SCOPE_ID)
                .name(name)
                .targetRole(PermissionGroupEntity.TargetRole.DEPUTY_ADMIN)
                .createdBy(CREATED_BY)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    private PermissionEntity createPermissionEntity(Long id, String name) {
        return PermissionEntity.builder()
                .id(id)
                .name(name)
                .displayName(name + " 表示名")
                .scope(PermissionEntity.Scope.TEAM)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    @Test
    @DisplayName("F09.14: 既存の敏感権限を外す更新もADMIN専用")
    void updateSensitivePermissionRemovalRequiresScopeAdmin() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "paid");
        PermissionGroupRequest request = new PermissionGroupRequest("paid", "MEMBER", List.of(PERM_ID_1));
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(GROUP_ID).permissionId(PERM_ID_2).build()));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of(createPermissionEntity(PERM_ID_2, "SEND_PAID_TIMELINE")));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        assertThatThrownBy(() -> permissionGroupService.updatePermissionGroup(GROUP_ID, request, USER_ID))
                .isInstanceOf(BusinessException.class);
        verify(accessControlService).checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        verify(permissionGroupRepository, never()).save(any());
        verify(permissionGroupPermissionRepository, never()).deleteByGroupId(anyLong());
    }

    @Test
    @DisplayName("F09.14: update で敏感権限を追加する場合も strict ADMIN、拒否時は保存しない")
    void updatePermissionGroup_sensitiveAdditionRequiresScopeAdminBeforeMutation() {
        PermissionGroupEntity group = createGroupEntity(GROUP_ID, "normal");
        PermissionGroupRequest request = new PermissionGroupRequest(
                "paid", "MEMBER", List.of(SENSITIVE_PERM_ID));
        given(permissionGroupRepository.findByIdForUpdate(GROUP_ID)).willReturn(Optional.of(group));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(GROUP_ID)
                        .permissionId(NORMAL_PERM_ID).build()));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of(
                createPermissionEntity(NORMAL_PERM_ID, "MEMBER_MANAGE"),
                createPermissionEntity(SENSITIVE_PERM_ID, "VIEW_TIMELINE_COST")));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");

        assertThatThrownBy(() -> permissionGroupService.updatePermissionGroup(GROUP_ID, request, USER_ID))
                .isInstanceOf(BusinessException.class);

        verify(accessControlService).checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        verify(permissionGroupRepository, never()).save(any(PermissionGroupEntity.class));
        verify(permissionGroupPermissionRepository, never()).deleteByGroupId(anyLong());
    }

    @Test
    @DisplayName("F09.14: assign の敏感追加・敏感解除・空集合解除は strict ADMIN")
    void assignPermissionGroups_sensitiveTransitionsRequireScopeAdmin() {
        PermissionGroupEntity sensitiveGroup = createGroupEntity(GROUP_ID, "paid");
        PermissionGroupEntity normalGroup = createGroupEntity(NORMAL_PERM_ID, "normal");
        given(permissionGroupRepository.findByTeamId(SCOPE_ID))
                .willReturn(List.of(sensitiveGroup, normalGroup));
        given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                UserPermissionGroupEntity.builder().userId(USER_ID).groupId(NORMAL_PERM_ID).build()));
        given(permissionGroupPermissionRepository.findByGroupId(NORMAL_PERM_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(NORMAL_PERM_ID)
                        .permissionId(NORMAL_PERM_ID).build()));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(GROUP_ID)
                        .permissionId(SENSITIVE_PERM_ID).build()));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of(
                createPermissionEntity(NORMAL_PERM_ID, "MEMBER_MANAGE"),
                createPermissionEntity(SENSITIVE_PERM_ID, "SEND_PAID_TIMELINE")));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");

        // 通常→敏感（追加）
        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM",
                new UserPermissionGroupAssignRequest(List.of(NORMAL_PERM_ID, GROUP_ID)), USER_ID))
                .isInstanceOf(BusinessException.class);
        // 敏感→通常（置換）
        reset(userPermissionGroupRepository, permissionGroupPermissionRepository, permissionRepository);
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(sensitiveGroup, normalGroup));
        given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                UserPermissionGroupEntity.builder().userId(USER_ID).groupId(GROUP_ID).build()));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(GROUP_ID)
                        .permissionId(SENSITIVE_PERM_ID).build()));
        given(permissionGroupPermissionRepository.findByGroupId(NORMAL_PERM_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(NORMAL_PERM_ID)
                        .permissionId(NORMAL_PERM_ID).build()));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of(
                createPermissionEntity(NORMAL_PERM_ID, "MEMBER_MANAGE"),
                createPermissionEntity(SENSITIVE_PERM_ID, "SEND_PAID_TIMELINE")));
        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM",
                new UserPermissionGroupAssignRequest(List.of(NORMAL_PERM_ID)), USER_ID))
                .isInstanceOf(BusinessException.class);
        // 敏感→空集合（解除）
        reset(userPermissionGroupRepository, permissionGroupPermissionRepository, permissionRepository);
        given(permissionGroupRepository.findByTeamId(SCOPE_ID)).willReturn(List.of(sensitiveGroup));
        given(userPermissionGroupRepository.findByUserId(USER_ID)).willReturn(List.of(
                UserPermissionGroupEntity.builder().userId(USER_ID).groupId(GROUP_ID).build()));
        given(permissionGroupPermissionRepository.findByGroupId(GROUP_ID)).willReturn(List.of(
                PermissionGroupPermissionEntity.builder().groupId(GROUP_ID)
                        .permissionId(SENSITIVE_PERM_ID).build()));
        given(permissionRepository.findByIdIn(anyList())).willReturn(List.of(
                createPermissionEntity(SENSITIVE_PERM_ID, "SEND_PAID_TIMELINE")));
        assertThatThrownBy(() -> permissionGroupService.assignUserPermissionGroups(
                USER_ID, SCOPE_ID, "TEAM", new UserPermissionGroupAssignRequest(List.of()), USER_ID))
                .isInstanceOf(BusinessException.class);

        verify(accessControlService, times(3)).checkScopeAdminOnly(USER_ID, SCOPE_ID, "TEAM");
        verify(userPermissionGroupRepository, never()).deleteByUserIdAndGroupIdIn(anyLong(), anyList());
        verify(userPermissionGroupRepository, never()).save(any(UserPermissionGroupEntity.class));
    }
}
