package com.mannschaft.app.role.service;

import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 AC-0159-106: 非公開化の role 側の後始末で、権限グループ割当の削除の本数が在籍サポーター数に依らず
 * （1,000 人まで）一定であること。権限グループがあり、在籍付きの GUEST もいる条件で固定する。
 *
 * <p>呼び出し元はサポーターだけを渡し、GUEST は role 側が GUEST の割当から引いて別の区分として消す。サポーターの区分に
 * GUEST を混ぜると、サポーター 999 人＋GUEST で 1,000 人を超え、区切りが 1 つ増える。</p>
 */
@DisplayName("MembersOnlyTransitionRoleService: 権限グループ割当の削除本数が一定（CMP-261124-0159 AC-0159-106）")
class MembersOnlyTransitionRoleServiceTest {

    private static final Long TEAM_ID = 10L;
    private static final Long GUEST_ROLE_ID = 7L;

    @ParameterizedTest(name = "サポーター {0} 人")
    @ValueSource(ints = {1, 999, 1000})
    @DisplayName("権限グループと在籍付き GUEST がいても、サポーター 1〜1,000 人で削除は区分ごとに 1 本（計 2 本）")
    void 削除本数は一定(int supporters) {
        RoleRepository roleRepository = mock(RoleRepository.class);
        UserRoleRepository userRoleRepository = mock(UserRoleRepository.class);
        PermissionGroupRepository permissionGroupRepository = mock(PermissionGroupRepository.class);
        UserPermissionGroupRepository userPermissionGroupRepository = mock(UserPermissionGroupRepository.class);
        InviteTokenRepository inviteTokenRepository = mock(InviteTokenRepository.class);
        RolePermissionCacheGenerationService generationService = mock(RolePermissionCacheGenerationService.class);
        MembersOnlyTransitionRoleService service = new MembersOnlyTransitionRoleService(roleRepository, userRoleRepository,
                permissionGroupRepository, userPermissionGroupRepository, inviteTokenRepository, generationService);

        RoleEntity guestRole = mock(RoleEntity.class);
        when(guestRole.getId()).thenReturn(GUEST_ROLE_ID);
        when(roleRepository.findByName("GUEST")).thenReturn(Optional.of(guestRole));
        // 在籍付きの GUEST（GUEST の割当が作った在籍を非公開化で終えた人）を含む GUEST 2 人
        when(userRoleRepository.findUserIdsByTeamIdAndRoleId(TEAM_ID, GUEST_ROLE_ID)).thenReturn(List.of(90_001L, 90_002L));
        PermissionGroupEntity group = mock(PermissionGroupEntity.class);
        when(group.getId()).thenReturn(5L);
        when(permissionGroupRepository.findByTeamId(TEAM_ID)).thenReturn(List.of(group));

        List<Long> supporterIds = LongStream.rangeClosed(1, supporters).boxed().toList();
        service.cleanUpForMembersOnlyTransition(TEAM_ID, supporterIds);

        long deletes = mockingDetails(userPermissionGroupRepository).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("deleteByGroupIdInAndUserIdIn"))
                .count();
        assertThat(deletes).as("権限グループ割当の削除の本数（サポーターの区分 1 本＋GUEST の区分 1 本）").isEqualTo(2);
        org.mockito.Mockito.verify(userPermissionGroupRepository).deleteByGroupIdInAndUserIdIn(List.of(5L),
                List.of(90_001L, 90_002L));
        org.mockito.Mockito.verify(userPermissionGroupRepository).deleteByGroupIdInAndUserIdIn(
                org.mockito.ArgumentMatchers.eq(List.of(5L)),
                org.mockito.ArgumentMatchers.argThat(ids -> ids.size() == supporters && !ids.contains(90_001L)));
        org.mockito.Mockito.verify(generationService, org.mockito.Mockito.times(1)).incrementGeneration("TEAM", TEAM_ID);
    }
}
