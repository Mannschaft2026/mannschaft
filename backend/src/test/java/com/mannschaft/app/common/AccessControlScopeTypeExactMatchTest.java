package com.mannschaft.app.common;

import com.mannschaft.app.family.repository.UserCareLinkRepository;
import com.mannschaft.app.family.service.FamilyCareLinkQuery;
import com.mannschaft.app.gdpr.service.GdprLastAdminWithdrawalErrorProvider;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.role.authorization.RoleScopeRoleQuery;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.DefaultAccessControlService;
import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 共通判定のスコープ種別の検査の単体テスト（CMP-261230-0814）。
 *
 * <p>{@code AccessControlServiceTest} の拒否型テストは {@code DenyTypeTestsFrozenGuardTest} が準備処理ごと固定しているため、
 * 種別の検査は別クラスに置く。実 DB での確認は {@code ScopeTypeExactMatchContractIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("管理者判定は種別が TEAM / ORGANIZATION の完全一致でなければ役割なしとする（CMP-261230-0814）")
class AccessControlScopeTypeExactMatchTest {

    private static final Long USER_ID = 1L;
    private static final Long SCOPE_ID = 10L;
    private static final Long ROLE_ID = 100L;

    @Mock
    private UserRoleRepository userRoleRepository;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private RoleService roleService;

    @Mock
    private UserCareLinkRepository userCareLinkRepository;

    @Mock
    private MembershipRepository membershipRepository;

    @Mock
    private OrganizationMembershipService organizationMembershipService;

    private AccessControlService accessControlService;

    /** どの検索経路に落ちても ADMIN の行が返る状態にし、種別・番号の検査だけが結果を決めるようにする。 */
    @BeforeEach
    void everyLookupReturnsAdmin() {
        accessControlService = new DefaultAccessControlService(
                userRoleRepository, roleRepository, roleService, membershipRepository, null,
                organizationMembershipService, new RoleScopeRoleQuery(userRoleRepository),
                List.of(new FamilyCareLinkQuery(userCareLinkRepository)),
                List.of(new GdprLastAdminWithdrawalErrorProvider()));
        UserRoleEntity adminRow = UserRoleEntity.builder()
                .id(1L).userId(USER_ID).roleId(ROLE_ID).teamId(SCOPE_ID).build();
        RoleEntity admin = RoleEntity.builder()
                .id(ROLE_ID).name("ADMIN").displayName("ADMIN").priority(2).isSystem(true).build();
        lenient().when(userRoleRepository.isActiveUser(USER_ID)).thenReturn(true);
        lenient().when(userRoleRepository.findByUserIdAndTeamId(any(), any())).thenReturn(Optional.of(adminRow));
        lenient().when(userRoleRepository.findByUserIdAndOrganizationId(any(), any()))
                .thenReturn(Optional.of(adminRow));
        lenient().when(roleRepository.findById(ROLE_ID)).thenReturn(Optional.of(admin));
    }

    private void assertNoRole(Long scopeId, String scopeType) {
        assertThat(accessControlService.isAdmin(USER_ID, scopeId, scopeType)).isFalse();
        assertThat(accessControlService.isAdminOrAbove(USER_ID, scopeId, scopeType)).isFalse();
        assertThat(accessControlService.canActAsScopeAdminOnly(USER_ID, scopeId, scopeType)).isFalse();
        assertForbidden(() -> accessControlService.checkAdminOrAbove(USER_ID, scopeId, scopeType));
        assertForbidden(() -> accessControlService.checkScopeAdminOnly(USER_ID, scopeId, scopeType));
        assertForbidden(() -> accessControlService.checkOwnerOrAdmin(USER_ID, 2L, scopeId, scopeType));
    }

    private void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"team", "Team", "tEAM", " TEAM", "TEAMS", "organization", "Organization",
            "ORGANIZATIONS", "UNKNOWN", "PLATFORM", "GLOBAL", "PERSONAL"})
    @DisplayName("対象外の種別は isAdmin 系が false・check 系が COMMON_002")
    void 対象外の種別は役割なし(String scopeType) {
        assertNoRole(SCOPE_ID, scopeType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("種別が正しくてもスコープ ID が null なら役割なし")
    void スコープIDがnullなら役割なし(String scopeType) {
        assertNoRole(null, scopeType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("正しい種別と ID の管理者は従来どおり通る")
    void 正しい種別の管理者は通る(String scopeType) {
        assertThat(accessControlService.isAdmin(USER_ID, SCOPE_ID, scopeType)).isTrue();
        assertThat(accessControlService.isAdminOrAbove(USER_ID, SCOPE_ID, scopeType)).isTrue();
        assertThat(accessControlService.canActAsScopeAdminOnly(USER_ID, SCOPE_ID, scopeType)).isTrue();
        accessControlService.checkAdminOrAbove(USER_ID, SCOPE_ID, scopeType);
        accessControlService.checkScopeAdminOnly(USER_ID, SCOPE_ID, scopeType);
        accessControlService.checkOwnerOrAdmin(USER_ID, 2L, SCOPE_ID, scopeType);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"team", "Team", "organization", "UNKNOWN", "PLATFORM", "GLOBAL", "PERSONAL"})
    @DisplayName("resolveEffectiveRoleNames は対象外の種別なら空を返し、所属も役割も引かない")
    void 一括解決は対象外の種別なら空(String scopeType) {
        assertThat(accessControlService.resolveEffectiveRoleNames(List.of(USER_ID), SCOPE_ID, scopeType)).isEmpty();
        verifyNoInteractions(membershipRepository, userRoleRepository);
    }
}
